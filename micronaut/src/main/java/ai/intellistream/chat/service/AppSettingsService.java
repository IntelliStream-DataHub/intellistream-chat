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
import ai.intellistream.chat.security.PublicBadRequestException;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reads/writes the singleton {@link AppSettings} row (branding, channel creation policy, email
 * exposure, public secret links). Serves reads from an immutable volatile snapshot refreshed
 * strictly after write transactions commit.
 */
@Singleton
public class AppSettingsService {

    static final int MAX_TITLE_LEN = 120;

    private final AppSettingsRepository repo;
    private final SynchronousTransactionManager<Connection> txManager;
    private volatile @Nullable AppSettings cached;
    private final AtomicLong writeVersion = new AtomicLong();
    private final Object cacheWriteLock = new Object();

    public AppSettingsService(AppSettingsRepository repo,
                              SynchronousTransactionManager<Connection> txManager) {
        this.repo = repo;
        this.txManager = txManager;
    }

    public AppSettings current() {
        var snapshot = cached;
        if (snapshot != null) {
            return snapshot;
        }
        long ver = writeVersion.get();
        var loaded = txManager.executeRead(status -> loadRow());
        synchronized (cacheWriteLock) {
            if (writeVersion.get() == ver) {
                cached = loaded;
            }
        }
        return loaded;
    }

    public AppSettings updateTitle(String title) {
        String trimmed = title == null ? "" : title.trim();
        if (trimmed.isEmpty()) {
            throw new PublicBadRequestException("Title cannot be empty");
        }
        if (trimmed.length() > MAX_TITLE_LEN) {
            throw new PublicBadRequestException("Title too long (max " + MAX_TITLE_LEN + " chars)");
        }
        return mutate(s -> new AppSettings(s.id(), trimmed, s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), s.exposeUserEmails(), s.channelCreation(),
                s.allowPublicSecrets(), Instant.now()));
    }

    public AppSettings setLogo(String filename, String contentType) {
        return setLogoReturningPrevious(filename, contentType).settings();
    }

    public record LogoChange(AppSettings settings, @Nullable String previousLogoPath) {}

    public LogoChange setLogoReturningPrevious(String filename, String contentType) {
        Instant now = Instant.now();
        var prev = new String[1];
        AppSettings saved = mutate(s -> {
            prev[0] = s.logoPath();
            return new AppSettings(s.id(), s.title(), filename, contentType, now,
                    s.exposeUserEmails(), s.channelCreation(), s.allowPublicSecrets(), now);
        });
        return new LogoChange(saved, prev[0]);
    }

    public AppSettings clearLogo() {
        return clearLogoReturningPrevious().settings();
    }

    public LogoChange clearLogoReturningPrevious() {
        var prev = new String[1];
        AppSettings saved = mutate(s -> {
            prev[0] = s.logoPath();
            return new AppSettings(s.id(), s.title(), null, null, null,
                    s.exposeUserEmails(), s.channelCreation(), s.allowPublicSecrets(), Instant.now());
        });
        return new LogoChange(saved, prev[0]);
    }

    public AppSettings setExposeUserEmails(boolean expose) {
        return mutate(s -> new AppSettings(s.id(), s.title(), s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), expose, s.channelCreation(), s.allowPublicSecrets(), Instant.now()));
    }

    public boolean publicSecretsAllowed() {
        return current().allowPublicSecrets();
    }

    public AppSettings setAllowPublicSecrets(boolean allow) {
        return mutate(s -> new AppSettings(s.id(), s.title(), s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), s.exposeUserEmails(), s.channelCreation(), allow, Instant.now()));
    }

    public ChannelCreationPolicy channelCreationPolicy() {
        return current().channelCreation();
    }

    public ChannelCreationPolicy setChannelCreationPolicy(@Nullable ChannelCreationPolicy policy) {
        var resolved = policy != null ? policy : ChannelCreationPolicy.EVERYONE;
        return mutate(s -> new AppSettings(s.id(), s.title(), s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), s.exposeUserEmails(), resolved, s.allowPublicSecrets(), Instant.now()))
                .channelCreation();
    }

    private AppSettings mutate(java.util.function.UnaryOperator<AppSettings> fn) {
        writeVersion.incrementAndGet();
        return txManager.executeWrite(status -> {
            AppSettings current = repo.findByIdForUpdate(AppSettings.SINGLETON_ID)
                    .orElseThrow(() -> new IllegalStateException("app_settings singleton row missing"));
            AppSettings next = fn.apply(current);
            AppSettings saved = repo.update(next);
            TxCallbacks.afterCommit(status, () -> {
                synchronized (cacheWriteLock) {
                    writeVersion.incrementAndGet();
                    cached = null;
                }
            });
            return saved;
        });
    }

    private AppSettings loadRow() {
        return repo.findById(AppSettings.SINGLETON_ID)
                .orElseThrow(() -> new IllegalStateException("app_settings singleton row missing"));
    }
}
