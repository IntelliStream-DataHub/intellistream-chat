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
import io.micronaut.transaction.TransactionDefinition;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * Reads and writes per-tenant {@link AppSettings} rows (branding, channel creation policy, email
 * exposure, public secret links). Serves reads from a version-guarded {@link ConcurrentHashMap}
 * keyed by {@code tenantId}, invalidated strictly after write transactions commit.
 */
@Singleton
public class AppSettingsService {

    static final int MAX_TITLE_LEN = 120;

    private final AppSettingsRepository repo;
    private final SynchronousTransactionManager<Connection> txManager;
    private final ConcurrentHashMap<Long, AppSettings> cacheByTenant = new ConcurrentHashMap<>();
    private final AtomicLong writeVersion = new AtomicLong();
    private final Object cacheWriteLock = new Object();

    public AppSettingsService(AppSettingsRepository repo,
                              SynchronousTransactionManager<Connection> txManager) {
        this.repo = repo;
        this.txManager = txManager;
    }

    public AppSettings current(long tenantId) {
        var snapshot = cacheByTenant.get(tenantId);
        if (snapshot != null) {
            return snapshot;
        }
        long ver = writeVersion.get();
        var loaded = txManager.executeRead(status -> repo.findById(tenantId)).orElse(null);
        if (loaded == null) {
            // Auto-provision default settings row if a tenant exists without one yet.
            // Use REQUIRES_NEW so calling current() from inside an outer @ReadOnly / executeRead
            // transaction (e.g. AdminController dashboard load) never fails on a READ ONLY connection.
            loaded = txManager.execute(TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                    status -> {
                        repo.insertIgnore(tenantId, AppSettings.DEFAULT_TITLE, Instant.now());
                        return repo.findById(tenantId)
                                .orElseThrow(() -> new IllegalStateException(
                                        "app_settings row missing for tenant " + tenantId));
                    });
        }
        synchronized (cacheWriteLock) {
            if (writeVersion.get() == ver) {
                cacheByTenant.put(tenantId, loaded);
            }
        }
        return loaded;
    }

    public AppSettings updateTitle(long tenantId, String title) {
        String trimmed = title == null ? "" : title.trim();
        if (trimmed.isEmpty()) {
            throw new PublicBadRequestException("Title cannot be empty");
        }
        if (trimmed.length() > MAX_TITLE_LEN) {
            throw new PublicBadRequestException("Title too long (max " + MAX_TITLE_LEN + " chars)");
        }
        return mutate(tenantId, s -> new AppSettings(s.tenantId(), trimmed, s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), s.exposeUserEmails(), s.channelCreation(),
                s.allowPublicSecrets(), Instant.now()));
    }

    public AppSettings setLogo(long tenantId, String relativePath, String contentType) {
        return setLogoReturningPrevious(tenantId, relativePath, contentType).settings();
    }

    public AppSettings updateLogo(long tenantId, String relativePath, String contentType) {
        return setLogo(tenantId, relativePath, contentType);
    }

    public record LogoChange(AppSettings settings, @Nullable String previousLogoPath) {}

    public LogoChange setLogoReturningPrevious(long tenantId, String relativePath, String contentType) {
        Instant now = Instant.now();
        var prev = new String[1];
        AppSettings saved = mutate(tenantId, s -> {
            prev[0] = s.logoPath();
            return new AppSettings(s.tenantId(), s.title(), relativePath, contentType, now,
                    s.exposeUserEmails(), s.channelCreation(), s.allowPublicSecrets(), now);
        });
        return new LogoChange(saved, prev[0]);
    }

    public AppSettings clearLogo(long tenantId) {
        return clearLogoReturningPrevious(tenantId).settings();
    }

    public LogoChange clearLogoReturningPrevious(long tenantId) {
        var prev = new String[1];
        AppSettings saved = mutate(tenantId, s -> {
            prev[0] = s.logoPath();
            return new AppSettings(s.tenantId(), s.title(), null, null, null,
                    s.exposeUserEmails(), s.channelCreation(), s.allowPublicSecrets(), Instant.now());
        });
        return new LogoChange(saved, prev[0]);
    }

    public AppSettings setExposeUserEmails(long tenantId, boolean expose) {
        return mutate(tenantId, s -> new AppSettings(s.tenantId(), s.title(), s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), expose, s.channelCreation(), s.allowPublicSecrets(), Instant.now()));
    }

    public boolean publicSecretsAllowed(long tenantId) {
        return current(tenantId).allowPublicSecrets();
    }

    public AppSettings setAllowPublicSecrets(long tenantId, boolean allow) {
        return mutate(tenantId, s -> new AppSettings(s.tenantId(), s.title(), s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), s.exposeUserEmails(), s.channelCreation(), allow, Instant.now()));
    }

    public ChannelCreationPolicy channelCreationPolicy(long tenantId) {
        return current(tenantId).channelCreation();
    }

    public ChannelCreationPolicy setChannelCreationPolicy(long tenantId, @Nullable ChannelCreationPolicy policy) {
        var resolved = policy != null ? policy : ChannelCreationPolicy.EVERYONE;
        return mutate(tenantId, s -> new AppSettings(s.tenantId(), s.title(), s.logoPath(), s.logoContentType(),
                s.logoUpdatedAt(), s.exposeUserEmails(), resolved, s.allowPublicSecrets(), Instant.now()))
                .channelCreation();
    }

    public ChannelCreationPolicy setChannelCreation(long tenantId, @Nullable ChannelCreationPolicy policy) {
        return setChannelCreationPolicy(tenantId, policy);
    }

    public void evictCache(long tenantId) {
        synchronized (cacheWriteLock) {
            writeVersion.incrementAndGet();
            cacheByTenant.remove(tenantId);
        }
    }

    /**
     * Builds the tenant-scoped relative branding logo path ({@code "{tenantId}/{filename}"}).
     */
    public static String tenantLogoRelativePath(long tenantId, String filename) {
        if (tenantId <= 0) {
            throw new IllegalArgumentException("Invalid tenantId: " + tenantId);
        }
        if (filename == null || filename.isBlank() || filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
            throw new IllegalArgumentException("Invalid logo filename");
        }
        return tenantId + "/" + filename;
    }

    /**
     * Resolves a stored {@code logoPath} under {@code brandingRoot} with strict path-containment
     * validation, supporting both new {@code "{tenantId}/logo-..."} paths and legacy flat V21 keys.
     */
    public static @Nullable Path resolveLogoPath(Path brandingRoot, @Nullable String logoPath) {
        if (logoPath == null || logoPath.isBlank()) {
            return null;
        }
        Path root = brandingRoot.toAbsolutePath().normalize();
        Path resolved = root.resolve(logoPath).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            return null;
        }
        return resolved;
    }

    private AppSettings mutate(long tenantId, UnaryOperator<AppSettings> fn) {
        writeVersion.incrementAndGet();
        return txManager.executeWrite(status -> {
            var existing = repo.findByTenantIdForUpdate(tenantId);
            if (existing.isEmpty()) {
                repo.insertIgnore(tenantId, AppSettings.DEFAULT_TITLE, Instant.now());
                existing = repo.findByTenantIdForUpdate(tenantId);
            }
            AppSettings current = existing.orElseThrow(
                    () -> new IllegalStateException("app_settings row missing for tenant " + tenantId));
            AppSettings next = fn.apply(current);
            AppSettings saved = repo.update(next);
            TxCallbacks.afterCommit(status, () -> {
                synchronized (cacheWriteLock) {
                    writeVersion.incrementAndGet();
                    cacheByTenant.remove(tenantId);
                }
            });
            return saved;
        });
    }
}
