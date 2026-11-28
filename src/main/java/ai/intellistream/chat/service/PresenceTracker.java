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

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory STOMP-session tracker. A user is "online" while at least one of their browser tabs
 * has a live STOMP connection. We track the actual set of STOMP session ids per user (not a bare
 * counter) so the connect/disconnect edges are idempotent: Spring documents that
 * {@code SessionDisconnectEvent} may be published more than once for a single session, and a
 * counter would double-decrement on the duplicate and wrongly drop a still-connected user
 * offline. Set membership makes a repeat add/remove of the same session id a no-op.
 *
 * <p>All mutations run inside {@link ConcurrentHashMap#compute} so the "did the set transition
 * empty↔non-empty" edge is computed atomically per user; the inner set is itself concurrent so
 * {@link #isOnline}/{@link #onlineUsernames} can read it without locking. The map never holds an
 * empty set (compute returns {@code null} to drop it), so its key set is exactly the online users.
 *
 * <p>It also holds <b>when each online user last did something</b>, which is what auto-AWAY is
 * derived from. That used to be {@code users.last_active_at}, and that column is a record of the
 * last authenticated <em>HTTP request</em> — which is a poor proxy for a person and was wrong in
 * both directions here. Someone reading a busy channel makes no HTTP requests at all, and neither
 * does someone chatting: a send goes over STOMP, and the send path is deliberately query-free, so
 * it never touches the column. Ten minutes of active conversation turned the sender yellow. Going
 * the other way, background polls kept the column fresh for a tab nobody was looking at.
 *
 * <p>So the browser reports it instead — {@code presence.js} pings over the socket when there is
 * real input — and it is kept here rather than written to the database because it changes every
 * few seconds, is worthless after a restart, and is only ever read together with the session set
 * next to it. Held only for users who are online; the entry is dropped with their last session.
 *
 * <p>State resets on app restart by design; the persisted custom status is the only thing that
 * survives. Single-instance only — multi-node would swap this for shared state (see the
 * horizontal-scaling notes / AGENTS.md's RateLimiter migration path).
 */
@Component
public class PresenceTracker {

    /** Per-user live sessions and last observed activity instant, kept together so disconnect
     *  and noteActivity can never race to leave an orphaned lastActivity entry behind. */
    private static final class UserState {
        final Set<String> sessionIds = ConcurrentHashMap.newKeySet();
        volatile Instant lastActivity;

        UserState(Instant initialActivity) {
            this.lastActivity = initialActivity;
        }
    }

    private final ConcurrentHashMap<String, UserState> sessions = new ConcurrentHashMap<>();

    public boolean connect(String username, String sessionId) {
        return connect(username, sessionId, Instant.now());
    }

    public boolean connect(String username, String sessionId, Instant lastInputAt) {
        if (username == null || username.isBlank() || sessionId == null) return false;
        var at = lastInputAt == null ? Instant.now() : lastInputAt;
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

    /** Returns true when this was the last session for {@code username} (i.e. they just went offline). */
    public boolean disconnect(String username, String sessionId) {
        if (username == null || username.isBlank() || sessionId == null) return false;
        boolean[] wentOffline = {false};
        sessions.compute(username, (k, state) -> {
            if (state == null) return null; // already gone — duplicate disconnect, no edge
            boolean removed = state.sessionIds.remove(sessionId);
            if (state.sessionIds.isEmpty()) {
                wentOffline[0] = removed; // only an edge if we actually removed a live session
                return null;              // drop the whole UserState (sessions + lastActivity)
            }
            return state;
        });
        return wentOffline[0];
    }

    public boolean isOnline(String username) {
        if (username == null) return false;
        var state = sessions.get(username);
        return state != null && !state.sessionIds.isEmpty();
    }

    public Set<String> onlineUsernames() {
        return Set.copyOf(sessions.keySet());
    }

    /** Zero-copy weakly-consistent view of online usernames for periodic sweeps. */
    public Set<String> onlineUsernamesView() {
        return java.util.Collections.unmodifiableSet(sessions.keySet());
    }

    public void noteActivity(String username) {
        noteActivity(username, Instant.now());
    }

    /** As {@link #noteActivity(String)}, with an explicit instant — for tests and for backdating. */
    public void noteActivity(String username, Instant at) {
        if (username == null || at == null) return;
        // Updating inside computeIfPresent guarantees an offline user can never leak an entry.
        sessions.computeIfPresent(username, (k, state) -> {
            state.lastActivity = at;
            return state;
        });
    }

    /** When this user was last seen doing something, or null if they are not online. */
    public Instant lastActivityAt(String username) {
        if (username == null) return null;
        var state = sessions.get(username);
        return state == null ? null : state.lastActivity;
    }

    public boolean isIdle(String username, Duration threshold, Instant now) {
        if (username == null) return false;
        var state = sessions.get(username);
        if (state == null || state.sessionIds.isEmpty()) return false;
        var last = state.lastActivity;
        if (last == null) return false;
        return Duration.between(last, now).compareTo(threshold) >= 0;
    }

    /** Test hook — wipes all sessions. */
    public void resetForTests() {
        sessions.clear();
    }
}
