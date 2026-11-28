/*
 * Copyright 2026 IntelliStream AS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.intellistream.chat.service;

import ai.intellistream.chat.domain.AppSettings;
import ai.intellistream.chat.domain.ChannelCreationPolicy;
import ai.intellistream.chat.repository.AppSettingsRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Reads / writes the singleton {@link AppSettings} row holding admin-editable branding
 * (topbar title and uploaded logo metadata). The Flyway V12 migration seeds the row, so
 * {@link #current()} always returns a non-null value once the schema is in place.
 *
 * <p>Reads are served from an in-memory volatile snapshot populated lazily and refreshed
 * after every mutating transaction commits, avoiding per-request DB round trips.
 */
@Service
public class AppSettingsService {

    static final int MAX_TITLE_LEN = 120;

    private final AppSettingsRepository repo;
    private volatile AppSettings cached;
    /** Bumped on every admin write so a racing cold-start load can never pin a stale snapshot. */
    private final java.util.concurrent.atomic.AtomicLong writeVersion =
            new java.util.concurrent.atomic.AtomicLong();

    public AppSettingsService(AppSettingsRepository repo) {
        this.repo = repo;
    }

    public AppSettings current() {
        var snapshot = cached;
        if (snapshot != null) {
            return snapshot;
        }
        long ver = writeVersion.get();
        var loaded = AppSettings.copyOf(loadManaged());
        if (writeVersion.get() == ver) {
            cached = loaded;
        }
        return loaded;
    }

    private AppSettings loadManaged() {
        return repo.findById(AppSettings.SINGLETON_ID)
                .orElseThrow(() -> new IllegalStateException(
                        "app_settings singleton row missing — Flyway V12 not applied?"));
    }

    private void publishAfterCommit(AppSettings updated) {
        writeVersion.incrementAndGet();
        var snapshot = AppSettings.copyOf(updated);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    writeVersion.incrementAndGet();
                    cached = snapshot;
                }
            });
        } else {
            cached = snapshot;
        }
    }

    @Transactional
    public AppSettings updateTitle(String title) {
        var trimmed = title == null ? "" : title.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Title cannot be empty");
        }
        if (trimmed.length() > MAX_TITLE_LEN) {
            throw new IllegalArgumentException("Title too long (max " + MAX_TITLE_LEN + " chars)");
        }
        var s = loadManaged();
        s.setTitle(trimmed);
        var saved = repo.save(s);
        publishAfterCommit(saved);
        return saved;
    }

    @Transactional
    public AppSettings setLogo(String filename, String contentType) {
        var s = loadManaged();
        s.setLogo(filename, contentType);
        var saved = repo.save(s);
        publishAfterCommit(saved);
        return saved;
    }

    @Transactional
    public AppSettings clearLogo() {
        var s = loadManaged();
        s.clearLogo();
        var saved = repo.save(s);
        publishAfterCommit(saved);
        return saved;
    }

    @Transactional
    public AppSettings setExposeUserEmails(boolean expose) {
        var s = loadManaged();
        s.setExposeUserEmails(expose);
        var saved = repo.save(s);
        publishAfterCommit(saved);
        return saved;
    }

    /** Whether one-time secrets may be opened without an account; see {@code SecretShareService}. */
    public boolean publicSecretsAllowed() {
        return current().isAllowPublicSecrets();
    }

    /** Admin action. */
    @Transactional
    public AppSettings setAllowPublicSecrets(boolean allow) {
        var s = loadManaged();
        s.setAllowPublicSecrets(allow);
        var saved = repo.save(s);
        publishAfterCommit(saved);
        return saved;
    }

    /**
     * Who may create channels. Read on every create, so it goes through the same cached settings
     * lookup the branding does rather than a query per attempt.
     */
    public ChannelCreationPolicy channelCreationPolicy() {
        return current().getChannelCreation();
    }

    /** Admin action. Null or unrecognised input falls back to the permissive default. */
    @Transactional
    public ChannelCreationPolicy setChannelCreationPolicy(ChannelCreationPolicy policy) {
        var settings = loadManaged();
        settings.setChannelCreation(policy);
        var saved = repo.save(settings);
        publishAfterCommit(saved);
        return saved.getChannelCreation();
    }
}
