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

import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory live WebSocket session tracker driving online/away presence and {@code @here}
 * resolution, strictly partitioned by {@code tenantId} and keyed by tenant-scoped {@code userId}
 * so identical handles across different workspaces never collide.
 */
@Singleton
public class PresenceTracker {

    private static final class UserState {
        final long tenantId;
        final long userId;
        final String username;
        final Set<String> sessionIds = ConcurrentHashMap.newKeySet(2);
        volatile Instant lastActivity;

        UserState(long tenantId, long userId, String username, Instant initialActivity) {
            this.tenantId = tenantId;
            this.userId = userId;
            this.username = username;
            this.lastActivity = initialActivity;
        }
    }

    private static final class TenantPresence {
        final ConcurrentHashMap<Long, UserState> byUserId = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, UserState> byUsername = new ConcurrentHashMap<>();
    }

    private final ConcurrentHashMap<Long, TenantPresence> byTenant = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, UserState> globalByUserId = new ConcurrentHashMap<>();

    public boolean connect(long tenantId, long userId, String username, String sessionId) {
        return connect(tenantId, userId, username, sessionId, Instant.now());
    }

    public boolean connect(long tenantId, long userId, String username, String sessionId,
                           @Nullable Instant lastInputAt) {
        if (userId < 0 || username == null || username.isBlank() || sessionId == null) {
            return false;
        }
        Instant at = lastInputAt == null ? Instant.now() : lastInputAt;
        boolean[] cameOnline = {false};
        byTenant.compute(tenantId, (tid, tp) -> {
            if (tp == null) {
                tp = new TenantPresence();
            }
            UserState state = tp.byUserId.get(userId);
            if (state == null) {
                state = new UserState(tenantId, userId, username, at);
                tp.byUserId.put(userId, state);
                tp.byUsername.put(username, state);
                globalByUserId.put(userId, state);
            } else {
                Instant known = state.lastActivity;
                if (known == null || at.isAfter(known)) {
                    state.lastActivity = at;
                }
                if (!username.equals(state.username)) {
                    tp.byUsername.remove(state.username, state);
                    UserState renamed = new UserState(tenantId, userId, username, state.lastActivity);
                    renamed.sessionIds.addAll(state.sessionIds);
                    state = renamed;
                    tp.byUserId.put(userId, state);
                    tp.byUsername.put(username, state);
                    globalByUserId.put(userId, state);
                }
            }
            boolean wasEmpty = state.sessionIds.isEmpty();
            state.sessionIds.add(sessionId);
            cameOnline[0] = wasEmpty && !state.sessionIds.isEmpty();
            return tp;
        });
        return cameOnline[0];
    }

    public boolean disconnect(long tenantId, long userId, @Nullable String username, String sessionId) {
        return disconnectReturningUsername(tenantId, userId, username, sessionId) != null;
    }

    /**
     * Removes {@code sessionId} for {@code userId} and returns the canonical username that just
     * transitioned offline (so even if the user renamed while connected, the last closing socket
     * still announces the current handle as offline), or {@code null} if still online elsewhere.
     */
    public @Nullable String disconnectReturningUsername(long tenantId, long userId,
                                                        @Nullable String username, String sessionId) {
        if (userId < 0 || sessionId == null) {
            return null;
        }
        String[] offlineUsername = {null};
        byTenant.computeIfPresent(tenantId, (tid, tp) -> {
            UserState state = tp.byUserId.get(userId);
            if (state == null) {
                return tp.byUserId.isEmpty() ? null : tp;
            }
            boolean removed = state.sessionIds.remove(sessionId);
            if (state.sessionIds.isEmpty()) {
                if (removed) {
                    offlineUsername[0] = state.username;
                }
                tp.byUserId.remove(userId, state);
                tp.byUsername.remove(state.username, state);
                if (username != null && !username.equals(state.username)) {
                    tp.byUsername.remove(username, state);
                }
                globalByUserId.remove(userId, state);
            }
            return tp.byUserId.isEmpty() ? null : tp;
        });
        return offlineUsername[0];
    }

    public boolean isOnline(long userId) {
        UserState state = globalByUserId.get(userId);
        return state != null && !state.sessionIds.isEmpty();
    }

    public boolean isOnline(long tenantId, @Nullable String username) {
        if (username == null) return false;
        TenantPresence tp = byTenant.get(tenantId);
        if (tp == null) return false;
        UserState state = tp.byUsername.get(username);
        return state != null && !state.sessionIds.isEmpty();
    }

    public Set<Long> onlineUserIdsView(long tenantId) {
        TenantPresence tp = byTenant.get(tenantId);
        return tp == null ? Set.of() : Collections.unmodifiableSet(tp.byUserId.keySet());
    }

    public Set<String> onlineUsernamesView(long tenantId) {
        TenantPresence tp = byTenant.get(tenantId);
        return tp == null ? Set.of() : Collections.unmodifiableSet(tp.byUsername.keySet());
    }

    public Set<Long> onlineTenantIds() {
        return Set.copyOf(byTenant.keySet());
    }

    public @Nullable String usernameForOnlineUser(long userId) {
        UserState state = globalByUserId.get(userId);
        return state == null ? null : state.username;
    }

    public void noteActivity(long userId) {
        noteActivity(userId, Instant.now());
    }

    public void noteActivity(long userId, @Nullable Instant at) {
        if (at == null) return;
        UserState state = globalByUserId.get(userId);
        if (state != null) {
            state.lastActivity = at;
        }
    }

    public void noteActivity(long tenantId, @Nullable String username, @Nullable Instant at) {
        if (username == null || at == null) return;
        TenantPresence tp = byTenant.get(tenantId);
        if (tp == null) return;
        UserState state = tp.byUsername.get(username);
        if (state != null) {
            state.lastActivity = at;
        }
    }

    public @Nullable Instant lastActivityAt(long userId) {
        UserState state = globalByUserId.get(userId);
        return state == null ? null : state.lastActivity;
    }

    public @Nullable Instant lastActivityAt(long tenantId, @Nullable String username) {
        if (username == null) return null;
        TenantPresence tp = byTenant.get(tenantId);
        if (tp == null) return null;
        UserState state = tp.byUsername.get(username);
        return state == null ? null : state.lastActivity;
    }

    public boolean isIdle(long userId, Duration threshold, Instant now) {
        UserState state = globalByUserId.get(userId);
        if (state == null || state.sessionIds.isEmpty()) return false;
        Instant last = state.lastActivity;
        return last != null && Duration.between(last, now).compareTo(threshold) >= 0;
    }

    public boolean isIdle(long tenantId, @Nullable String username, Duration threshold, Instant now) {
        if (username == null) return false;
        TenantPresence tp = byTenant.get(tenantId);
        if (tp == null) return false;
        UserState state = tp.byUsername.get(username);
        if (state == null || state.sessionIds.isEmpty()) return false;
        Instant last = state.lastActivity;
        return last != null && Duration.between(last, now).compareTo(threshold) >= 0;
    }

    public void resetForTests() {
        byTenant.clear();
        globalByUserId.clear();
    }
}
