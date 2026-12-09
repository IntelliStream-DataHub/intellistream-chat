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
import ai.intellistream.chat.web.dto.PresenceDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Combines the in-memory {@link PresenceTracker} (online/offline) with persisted custom
 * statuses ({@link UserPresence}) into the {@link PresenceDto} clients consume.
 *
 * <p>Status auto-clears are applied lazily on read: when {@code statusClearAt} is in the past,
 * the row's emoji/text are returned as {@code null}. We don't actively wipe the DB row — a
 * later {@code setStatus} or {@code clearStatus} call resets it. This keeps the service free
 * of scheduled jobs.
 */
@Service
public class PresenceService {

    private static final int MAX_EMOJI_LEN = 16;
    private static final int MAX_TEXT_LEN = 120;
    private static final int BATCH_CHUNK_SIZE = 1000;
    private static final int CACHE_MAX_ENTRIES = 100_000;
    private static final long CACHE_TTL_NANOS = Duration.ofMinutes(5).toNanos();

    private record CachedRow(PresenceKind manualKind, String emoji, String text,
                             Instant clearAt, long expiresAtNanos) {
        boolean isExpired(long nowNanos) { return expiresAtNanos - nowNanos <= 0; }
        boolean hasActiveStatus(Instant now) {
            if ((emoji == null || emoji.isBlank()) && (text == null || text.isBlank())) return false;
            return clearAt == null || clearAt.isAfter(now);
        }
        static CachedRow of(UserPresence row, long expiresAtNanos) {
            if (row == null) return new CachedRow(null, null, null, null, expiresAtNanos);
            return new CachedRow(row.getManualKind(), row.getStatusEmoji(), row.getStatusText(),
                    row.getStatusClearAt(), expiresAtNanos);
        }
    }

    private final UserPresenceRepository repo;
    private final PresenceTracker tracker;
    private final Duration awayThreshold;
    private final java.util.concurrent.ConcurrentHashMap<Long, CachedRow> cacheByUserId =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Monotonic counter bumped on writes so a concurrent cache-miss read never overwrites a fresher write. */
    private final java.util.concurrent.atomic.AtomicLong writeVersion =
            new java.util.concurrent.atomic.AtomicLong();

    public PresenceService(UserPresenceRepository repo,
                           PresenceTracker tracker,
                           @Value("${ichat.presence.away-after-minutes:1}") int awayAfterMinutes) {
        this.repo = repo;
        this.tracker = tracker;
        this.awayThreshold = Duration.ofMinutes(Math.max(1, awayAfterMinutes));
    }

    private void cacheAfterCommit(Long userId, UserPresence saved) {
        if (userId == null) return;
        writeVersion.incrementAndGet();
        var entry = CachedRow.of(saved, System.nanoTime() + CACHE_TTL_NANOS);
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            writeVersion.incrementAndGet();
                            putCache(userId, entry);
                        }
                    });
        } else {
            putCache(userId, entry);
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

    /**
     * The idle threshold before auto-AWAY kicks in ({@code ichat.presence.away-after-minutes}).
     *
     * <p>One minute, not ten. Ten was chosen when idleness was inferred from
     * {@code users.last_active_at} — the last authenticated HTTP request — which needed a long
     * window because it was so lossy: a person actively chatting produces no HTTP requests at all,
     * so a short threshold turned them yellow mid-conversation. Now that the browser reports real
     * input ({@link PresenceTracker#noteActivity}), the signal means what it says and the window
     * can be as short as the thing it describes. A minute away from the keyboard is a minute away.
     */
    public Duration awayThreshold() {
        return awayThreshold;
    }

    /** Persist (or update) the custom status row for {@code user}. Returns the resulting DTO. */
    @Transactional
    public PresenceDto setStatus(User user, String emoji, String text, Instant clearAt) {
        var trimmedEmoji = emoji == null ? null : emoji.trim();
        var trimmedText = text == null ? null : text.trim();
        if (trimmedEmoji != null && trimmedEmoji.length() > MAX_EMOJI_LEN) {
            throw new IllegalArgumentException("Status emoji too long");
        }
        if (trimmedText != null && trimmedText.length() > MAX_TEXT_LEN) {
            throw new IllegalArgumentException("Status text too long (max " + MAX_TEXT_LEN + " chars)");
        }
        if ((trimmedEmoji == null || trimmedEmoji.isEmpty())
                && (trimmedText == null || trimmedText.isEmpty())) {
            // Treat "set with no content" as a clear so callers don't have to special-case.
            return clearStatus(user);
        }
        // Ensure the row exists race-free (N1) so two concurrent first-time status writes don't
        // both INSERT and abort the tx; then update the loaded entity.
        repo.insertRowIgnore(user.getId());
        var row = repo.findById(user.getId()).orElseThrow();
        row.setStatus(emptyToNull(trimmedEmoji), emptyToNull(trimmedText), clearAt);
        var saved = repo.save(row);
        cacheAfterCommit(user.getId(), saved);
        return toDto(user.getUsername(), saved, tracker.isOnline(user.getUsername()), Instant.now());
    }

    @Transactional
    public PresenceDto clearStatus(User user) {
        var row = repo.findById(user.getId()).orElse(null);
        if (row != null) {
            row.clearStatus();
            row = repo.save(row);
        }
        cacheAfterCommit(user.getId(), row);
        // Custom-status emoji is gone but the manual KIND override (Away/DND/Offline)
        // stays — those are independent. Recompute the effective DTO so a user who's
        // marked themselves Away keeps the yellow dot after clearing their lunch emoji.
        return toDto(user.getUsername(), row, tracker.isOnline(user.getUsername()), Instant.now());
    }

    /**
     * Apply a manual presence override. Passing {@link PresenceKind#ACTIVE} (or null)
     * clears the override, taking the user back to the auto-derived state. The other
     * three values are persisted to {@code user_presence.manual_status_kind}.
     */
    @Transactional
    public PresenceDto setKind(User user, PresenceKind kind) {
        // Ensure the row exists race-free (N1) before updating the loaded entity.
        repo.insertRowIgnore(user.getId());
        var row = repo.findById(user.getId()).orElseThrow();
        row.setManualKind(kind);
        var saved = repo.save(row);
        cacheAfterCommit(user.getId(), saved);
        return toDto(user.getUsername(), saved, tracker.isOnline(user.getUsername()), Instant.now());
    }

    /** Clear the manual override; equivalent to {@code setKind(user, ACTIVE)}. */
    @Transactional
    public PresenceDto clearKind(User user) {
        return setKind(user, PresenceKind.ACTIVE);
    }

    /** Single-user lookup, used by the WS connect listener and activity handler. Served from cache on hit. */
    public PresenceDto presenceFor(User user) {
        var now = Instant.now();
        var online = tracker.isOnline(user.getUsername());
        var userId = user.getId();
        if (userId != null) {
            long nowNanos = System.nanoTime();
            var hit = cacheByUserId.get(userId);
            if (hit != null && !hit.isExpired(nowNanos)) {
                return toDtoFromCached(user.getUsername(), hit, online, now);
            }
            long ver = writeVersion.get();
            var row = repo.findById(userId).orElse(null);
            if (writeVersion.get() == ver) {
                putCache(userId, CachedRow.of(row, System.nanoTime() + CACHE_TTL_NANOS));
            }
            return toDto(user.getUsername(), row, online, now);
        }
        return toDto(user.getUsername(), null, online, now);
    }

    /**
     * Batch lookup for the topbar / sidebar avatars and idle sweeps. Chunked at 1,000 usernames
     * per SQL IN clause so large online sets never exceed Postgres's 65,535 bind-parameter limit.
     */
    @Transactional(readOnly = true)
    public List<PresenceDto> presenceFor(Collection<String> usernames) {
        if (usernames == null || usernames.isEmpty()) return List.of();
        var lc = usernames.stream().filter(s -> s != null && !s.isBlank())
                .map(String::toLowerCase).distinct().toList();
        if (lc.isEmpty()) return List.of();
        var byUsername = new HashMap<String, UserPresence>(lc.size());
        long ver = writeVersion.get();
        long nowNanos = System.nanoTime();
        for (int from = 0; from < lc.size(); from += BATCH_CHUNK_SIZE) {
            var chunk = lc.subList(from, Math.min(from + BATCH_CHUNK_SIZE, lc.size()));
            for (var r : repo.findByUsernames(chunk)) {
                byUsername.put(r.getUser().getUsername().toLowerCase(), r);
                if (r.getUser().getId() != null && writeVersion.get() == ver) {
                    putCache(r.getUser().getId(), CachedRow.of(r, nowNanos + CACHE_TTL_NANOS));
                }
            }
        }
        var now = Instant.now();
        var out = new ArrayList<PresenceDto>(lc.size());
        for (var username : usernames) {
            if (username == null || username.isBlank()) continue;
            var row = byUsername.get(username.toLowerCase());
            out.add(toDto(username, row, tracker.isOnline(username), now));
        }
        return out;
    }

    private PresenceDto toDtoFromCached(String username, CachedRow row, boolean online, Instant now) {
        var manual = row.manualKind();
        PresenceKind kind;
        if (manual != null) {
            kind = manual;
        } else if (!online) {
            kind = PresenceKind.OFFLINE;
        } else if (tracker.isIdle(username, awayThreshold, now)) {
            kind = PresenceKind.AWAY;
        } else {
            kind = PresenceKind.ACTIVE;
        }
        var onlineFlag = kind == PresenceKind.ACTIVE;
        if (!row.hasActiveStatus(now)) {
            return new PresenceDto(username, onlineFlag, kind, null, null, null);
        }
        return new PresenceDto(username, onlineFlag, kind, row.emoji(), row.text(), row.clearAt());
    }

    /**
     * The three-way derivation, in one place.
     *
     * <ul>
     *   <li><b>OFFLINE means there is no live WebSocket</b>, and nothing else does. A person with
     *       a window open is never grey — they are green or yellow.</li>
     *   <li><b>AWAY means connected but not doing anything</b> for {@link #awayThreshold}, where
     *       "doing anything" is real input in the browser, reported over the socket. It used to be
     *       "no authenticated HTTP request lately", which is a different question with a different
     *       answer: someone chatting over STOMP makes no HTTP requests, so the busiest person in
     *       the room went yellow while they typed.</li>
     *   <li><b>A manual override beats both</b>, always. Someone who set themselves DND stays DND
     *       through idleness, activity and a reconnect — see {@code manualDndSurvives…} in
     *       PresenceFlowIT.</li>
     * </ul>
     */
    private PresenceDto toDto(String username, UserPresence row, boolean online, Instant now) {
        var manual = row == null ? null : row.getManualKind();
        PresenceKind kind;
        if (manual != null) {
            kind = manual;
        } else if (!online) {
            kind = PresenceKind.OFFLINE;
        } else if (tracker.isIdle(username, awayThreshold, now)) {
            kind = PresenceKind.AWAY;
        } else {
            kind = PresenceKind.ACTIVE;
        }
        // Backwards-compat boolean: only true when truly active (auto, no override, recent).
        var onlineFlag = kind == PresenceKind.ACTIVE;
        if (row == null || !row.hasActiveStatus(now)) {
            return new PresenceDto(username, onlineFlag, kind, null, null, null);
        }
        return new PresenceDto(username, onlineFlag, kind,
                row.getStatusEmoji(), row.getStatusText(), row.getStatusClearAt());
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isEmpty()) ? null : s;
    }

    /**
     * Snapshot of every user that currently has a live STOMP session AND a persisted status.
     * Used by the page-load endpoint so the sidebar can paint dots + statuses without waiting
     * for a {@code /topic/presence} broadcast to fire.
     */
    @Transactional(readOnly = true)
    public Map<String, PresenceDto> snapshotOnline() {
        var online = tracker.onlineUsernames();
        if (online.isEmpty()) return Map.of();
        var dtos = presenceFor(online);
        var out = new HashMap<String, PresenceDto>(dtos.size());
        for (var d : dtos) out.put(d.username(), d);
        return out;
    }
}
