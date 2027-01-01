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
 * resolution, keeping each online user's session set and last real-input timestamp atomically
 * coupled inside {@link ConcurrentHashMap#compute}.
 */
@Singleton
public class PresenceTracker {

    private static final class UserState {
        final Set<String> sessionIds = ConcurrentHashMap.newKeySet(2);
        volatile Instant lastActivity;

        UserState(Instant initialActivity) {
            this.lastActivity = initialActivity;
        }
    }

    private final ConcurrentHashMap<String, UserState> sessions = new ConcurrentHashMap<>();

    public boolean connect(String username, String sessionId) {
        return connect(username, sessionId, Instant.now());
    }

    public boolean connect(String username, String sessionId, @Nullable Instant lastInputAt) {
        if (username == null || username.isBlank() || sessionId == null) return false;
        Instant at = lastInputAt == null ? Instant.now() : lastInputAt;
        boolean[] cameOnline = {false};
        sessions.compute(username, (k, state) -> {
            if (state == null) {
                state = new UserState(at);
            } else {
                var known = state.lastActivity;
                if (known == null || at.isAfter(known)) {
                    state.lastActivity = at;
                }
            }
            boolean wasEmpty = state.sessionIds.isEmpty();
            state.sessionIds.add(sessionId);
            cameOnline[0] = wasEmpty && !state.sessionIds.isEmpty();
            return state;
        });
        return cameOnline[0];
    }

    public boolean disconnect(String username, String sessionId) {
        if (username == null || username.isBlank() || sessionId == null) return false;
        boolean[] wentOffline = {false};
        sessions.compute(username, (k, state) -> {
            if (state == null) return null;
            boolean removed = state.sessionIds.remove(sessionId);
            if (state.sessionIds.isEmpty()) {
                wentOffline[0] = removed;
                return null;
            }
            return state;
        });
        return wentOffline[0];
    }

    public boolean isOnline(@Nullable String username) {
        if (username == null) return false;
        var state = sessions.get(username);
        return state != null && !state.sessionIds.isEmpty();
    }

    public Set<String> onlineUsernames() {
        return Set.copyOf(sessions.keySet());
    }

    public Set<String> onlineUsernamesView() {
        return Collections.unmodifiableSet(sessions.keySet());
    }

    public void noteActivity(String username) {
        noteActivity(username, Instant.now());
    }

    public void noteActivity(@Nullable String username, @Nullable Instant at) {
        if (username == null || at == null) return;
        sessions.computeIfPresent(username, (k, state) -> {
            state.lastActivity = at;
            return state;
        });
    }

    public @Nullable Instant lastActivityAt(@Nullable String username) {
        if (username == null) return null;
        var state = sessions.get(username);
        return state == null ? null : state.lastActivity;
    }

    public boolean isIdle(@Nullable String username, Duration threshold, Instant now) {
        if (username == null) return false;
        var state = sessions.get(username);
        if (state == null || state.sessionIds.isEmpty()) return false;
        var last = state.lastActivity;
        if (last == null) return false;
        return Duration.between(last, now).compareTo(threshold) >= 0;
    }

    public void resetForTests() {
        sessions.clear();
    }
}
