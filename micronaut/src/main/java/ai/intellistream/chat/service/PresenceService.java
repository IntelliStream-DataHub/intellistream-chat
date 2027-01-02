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

import ai.intellistream.chat.domain.PresenceKind;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.domain.UserPresence;
import ai.intellistream.chat.repository.UserPresenceRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.web.dto.PresenceDto;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Combines tenant-partitioned in-memory {@link PresenceTracker} with persisted custom statuses
 * ({@link UserPresence}) using a 5-minute version-guarded in-memory cache refreshed strictly after
 * write commit.
 */
@Singleton
public class PresenceService {

    private static final int MAX_EMOJI_LEN = 16;
    private static final int MAX_TEXT_LEN = 120;
    private static final int BATCH_CHUNK_SIZE = 1000;
    private static final int CACHE_MAX_ENTRIES = 100_000;
    private static final long CACHE_TTL_NANOS = Duration.ofMinutes(5).toNanos();

    private record CachedRow(
            @Nullable PresenceKind manualKind,
            @Nullable String emoji,
            @Nullable String text,
            @Nullable Instant clearAt,
            long expiresAtNanos
    ) {
        boolean isExpired(long nowNanos) {
            return expiresAtNanos - nowNanos <= 0;
        }

        boolean hasActiveStatus(Instant now) {
            if ((emoji == null || emoji.isBlank()) && (text == null || text.isBlank())) return false;
            return clearAt == null || clearAt.isAfter(now);
        }

        static CachedRow of(@Nullable UserPresence row, long expiresAtNanos) {
            if (row == null) return new CachedRow(null, null, null, null, expiresAtNanos);
            return new CachedRow(row.manualKind(), row.statusEmoji(), row.statusText(),
                    row.statusClearAt(), expiresAtNanos);
        }
    }

    private final UserPresenceRepository repo;
    private final UserRepository users;
    private final PresenceTracker tracker;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Duration awayThreshold;
    private final ConcurrentHashMap<Long, CachedRow> cacheByUserId = new ConcurrentHashMap<>();
    private final AtomicLong writeVersion = new AtomicLong();
    private final Object cacheWriteLock = new Object();

    public PresenceService(UserPresenceRepository repo,
                           UserRepository users,
                           PresenceTracker tracker,
                           SynchronousTransactionManager<Connection> txManager,
                           @Value("${ichat.presence.away-after-minutes:1}") int awayAfterMinutes) {
        this.repo = repo;
        this.users = users;
        this.tracker = tracker;
        this.txManager = txManager;
        this.awayThreshold = Duration.ofMinutes(Math.max(1, awayAfterMinutes));
    }

    public Duration awayThreshold() {
        return awayThreshold;
    }

    public PresenceDto setStatus(User user, @Nullable String emoji, @Nullable String text, @Nullable Instant clearAt) {
        String trimmedEmoji = emoji == null ? null : emoji.trim();
        String trimmedText = text == null ? null : text.trim();
        if (trimmedEmoji != null && trimmedEmoji.length() > MAX_EMOJI_LEN) {
            throw new PublicBadRequestException("Status emoji too long");
        }
        if (trimmedText != null && trimmedText.length() > MAX_TEXT_LEN) {
            throw new PublicBadRequestException("Status text too long (max " + MAX_TEXT_LEN + " chars)");
        }
        if ((trimmedEmoji == null || trimmedEmoji.isEmpty()) && (trimmedText == null || trimmedText.isEmpty())) {
            return clearStatus(user);
        }
        writeVersion.incrementAndGet();
        UserPresence saved = txManager.executeWrite(status -> {
            Instant now = Instant.now();
            repo.insertRowIgnore(user.id(), now);
            var existing = repo.findByUserIdForUpdate(user.id()).orElseThrow();
            var updated = new UserPresence(existing.userId(), emptyToNull(trimmedEmoji), emptyToNull(trimmedText),
                    clearAt, existing.manualKind(), now);
            var res = repo.update(updated);
            TxCallbacks.afterCommit(status, () -> invalidateCacheAfterWrite(user.id()));
            return res;
        });
        Instant now = Instant.now();
        return toDto(user.username(), saved, isOnline(user), isIdle(user, now), now);
    }

    public PresenceDto clearStatus(User user) {
        writeVersion.incrementAndGet();
        UserPresence saved = txManager.executeWrite(status -> {
            var existing = repo.findByUserIdForUpdate(user.id()).orElse(null);
            if (existing == null) {
                TxCallbacks.afterCommit(status, () -> invalidateCacheAfterWrite(user.id()));
                return null;
            }
            var updated = new UserPresence(existing.userId(), null, null, null,
                    existing.manualKind(), Instant.now());
            var res = repo.update(updated);
            TxCallbacks.afterCommit(status, () -> invalidateCacheAfterWrite(user.id()));
            return res;
        });
        Instant now = Instant.now();
        return toDto(user.username(), saved, isOnline(user), isIdle(user, now), now);
    }

    public PresenceDto setKind(User user, @Nullable PresenceKind kind) {
        PresenceKind stored = (kind == null || kind == PresenceKind.ACTIVE) ? null : kind;
        writeVersion.incrementAndGet();
        UserPresence saved = txManager.executeWrite(status -> {
            Instant now = Instant.now();
            repo.insertRowIgnore(user.id(), now);
            var existing = repo.findByUserIdForUpdate(user.id()).orElseThrow();
            var updated = new UserPresence(existing.userId(), existing.statusEmoji(), existing.statusText(),
                    existing.statusClearAt(), stored, now);
            var res = repo.update(updated);
            TxCallbacks.afterCommit(status, () -> invalidateCacheAfterWrite(user.id()));
            return res;
        });
        Instant now = Instant.now();
        return toDto(user.username(), saved, isOnline(user), isIdle(user, now), now);
    }

    public PresenceDto clearKind(User user) {
        return setKind(user, PresenceKind.ACTIVE);
    }

    public PresenceDto presenceFor(User user) {
        Instant now = Instant.now();
        boolean online = isOnline(user);
        boolean idle = online && isIdle(user, now);
        Long userId = user.id();
        if (userId == null) {
            return toDto(user.username(), null, online, idle, now);
        }
        long nowNanos = System.nanoTime();
        var hit = cacheByUserId.get(userId);
        if (hit != null && !hit.isExpired(nowNanos)) {
            return toDtoFromCached(user.username(), hit, online, idle, now);
        }
        long ver = writeVersion.get();
        var row = txManager.executeRead(status -> repo.findById(userId).orElse(null));
        synchronized (cacheWriteLock) {
            if (writeVersion.get() == ver) {
                putCache(userId, CachedRow.of(row, System.nanoTime() + CACHE_TTL_NANOS));
            }
        }
        return toDto(user.username(), row, online, idle, now);
    }

    public List<PresenceDto> presenceFor(User viewer, Collection<String> usernames) {
        if (viewer == null || viewer.tenantId() == null) return List.of();
        return presenceFor(viewer.tenantId(), usernames);
    }

    public List<PresenceDto> presenceFor(long tenantId, Collection<String> usernames) {
        if (usernames == null || usernames.isEmpty()) return List.of();
        List<String> lc = usernames.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        if (lc.isEmpty()) return List.of();

        var byUsername = new HashMap<String, UserPresence>(lc.size());
        long ver = writeVersion.get();
        long nowNanos = System.nanoTime();
        txManager.executeRead(status -> {
            for (int from = 0; from < lc.size(); from += BATCH_CHUNK_SIZE) {
                var chunk = lc.subList(from, Math.min(from + BATCH_CHUNK_SIZE, lc.size()));
                var matchedUsers = users.findByTenantIdAndLowerUsernameIn(tenantId, chunk);
                if (matchedUsers.isEmpty()) continue;
                var usernameById = new HashMap<Long, String>(matchedUsers.size());
                for (var u : matchedUsers) {
                    if (u.id() != null) usernameById.put(u.id(), u.username().toLowerCase(Locale.ROOT));
                }
                for (var row : repo.findByUserIdIn(usernameById.keySet())) {
                    String uname = usernameById.get(row.userId());
                    if (uname != null) {
                        byUsername.put(uname, row);
                    }
                    synchronized (cacheWriteLock) {
                        if (writeVersion.get() == ver) {
                            putCache(row.userId(), CachedRow.of(row, nowNanos + CACHE_TTL_NANOS));
                        }
                    }
                }
            }
            return null;
        });

        Instant now = Instant.now();
        var out = new ArrayList<PresenceDto>(lc.size());
        for (String username : usernames) {
            if (username == null || username.isBlank()) continue;
            var row = byUsername.get(username.toLowerCase(Locale.ROOT));
            boolean online = tracker.isOnline(tenantId, username);
            boolean idle = online && tracker.isIdle(tenantId, username, awayThreshold, now);
            out.add(toDto(username, row, online, idle, now));
        }
        return out;
    }

    private boolean isOnline(User user) {
        if (user.id() != null) {
            return tracker.isOnline(user.id());
        }
        return user.tenantId() != null && tracker.isOnline(user.tenantId(), user.username());
    }

    private boolean isIdle(User user, Instant now) {
        if (user.id() != null) {
            return tracker.isIdle(user.id(), awayThreshold, now);
        }
        return user.tenantId() != null && tracker.isIdle(user.tenantId(), user.username(), awayThreshold, now);
    }

    private void invalidateCacheAfterWrite(@Nullable Long userId) {
        if (userId == null) return;
        synchronized (cacheWriteLock) {
            writeVersion.incrementAndGet();
            cacheByUserId.remove(userId);
        }
    }

    private void putCache(Long userId, CachedRow entry) {
        if (cacheByUserId.size() >= CACHE_MAX_ENTRIES) {
            long now = System.nanoTime();
            cacheByUserId.entrySet().removeIf(e -> e.getValue().isExpired(now));
            if (cacheByUserId.size() >= CACHE_MAX_ENTRIES) {
                int toDrop = CACHE_MAX_ENTRIES / 4;
                var it = cacheByUserId.keySet().iterator();
                while (it.hasNext() && toDrop-- > 0) {
                    it.next();
                    it.remove();
                }
            }
        }
        cacheByUserId.put(userId, entry);
    }

    private PresenceDto toDto(String username, @Nullable UserPresence row, boolean online, boolean idle, Instant now) {
        return toDtoFromCached(username, CachedRow.of(row, Long.MAX_VALUE), online, idle, now);
    }

    private PresenceDto toDtoFromCached(String username, CachedRow row, boolean connected, boolean idle, Instant now) {
        PresenceKind manual = row.manualKind();
        boolean isManual = manual != null && manual != PresenceKind.ACTIVE;
        PresenceKind kind;
        // Manual override (AWAY / DND / OFFLINE) ALWAYS wins over socket connectivity, matching
        // Spring's PresenceService and AGENTS.md.
        if (isManual) {
            kind = manual;
        } else if (!connected) {
            kind = PresenceKind.OFFLINE;
        } else if (idle) {
            kind = PresenceKind.AWAY;
        } else {
            kind = PresenceKind.ACTIVE;
        }
        // Contract expected by static/js/presence.js: online is strictly (kind == ACTIVE).
        boolean effectiveOnline = kind == PresenceKind.ACTIVE;
        boolean hasStatus = row.hasActiveStatus(now);
        return new PresenceDto(
                username,
                effectiveOnline,
                kind,
                hasStatus ? row.emoji() : null,
                hasStatus ? row.text() : null,
                hasStatus ? row.clearAt() : null);
    }

    private static @Nullable String emptyToNull(@Nullable String s) {
        return (s == null || s.isEmpty()) ? null : s;
    }
}
