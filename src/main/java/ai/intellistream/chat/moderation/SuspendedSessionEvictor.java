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

package ai.intellistream.chat.moderation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds the live WebSocket sessions so a ban can hang up on them.
 *
 * <p>Blocking future frames is not enough. A suspended user with an open socket keeps a subscribed,
 * receiving connection to every channel they were in: the moderation action people expect from
 * "suspend" is that the client goes dead, not that it silently stops being able to type. Nothing in
 * Spring's messaging layer offers that — {@code SimpUserRegistry} enumerates sessions but its
 * {@code SimpSession} is a read-only view with no handle on the transport, and there is no
 * "disconnect this user" on the broker. The socket itself is reachable only from the
 * {@link WebSocketHandler}, so this class installs a decorator to keep a reference to each one.
 *
 * <p><b>Sessions are keyed by STOMP session id and tagged with a user id at CONNECT.</b> The
 * decorator sees the socket before STOMP exists, so a freshly-accepted connection is recorded
 * untagged and {@code StompAuthorizationConfig} calls {@link #bind} once it has resolved the domain
 * user for that session. An untagged session is one that has not completed a STOMP CONNECT, and
 * therefore has not been authorized to do anything either — it cannot subscribe or send, and its
 * CONNECT will be refused because that path re-reads the account from the database.
 *
 * <p>The user id, not the principal name, is the tag. Those two are not interchangeable here: the
 * principal name is Keycloak's {@code preferred_username} while the domain username is a sanitized,
 * collision-suffixed derivative of it, and they differ for exactly the email-shaped accounts that a
 * ban is most likely to be aimed at (see the N19 note in {@code ChatWebSocketController}).
 *
 * <p>A secondary {@code userId → Set<sessionId>} index ({@link #sessionsByUser}), updated
 * atomically inside {@code sessions.computeIfPresent} and {@code afterConnectionClosed}, keeps
 * {@link #closeAllFor}, {@link #sessionIdsFor}, and {@link #usernamesFor} O(user's open tabs)
 * instead of scanning all live sockets.
 */
@Component
public class SuspendedSessionEvictor implements WebSocketMessageBrokerConfigurer, WebSocketHandlerDecoratorFactory {

    private static final Logger log = LoggerFactory.getLogger(SuspendedSessionEvictor.class);

    /** 1008 Policy Violation — the standard "you are not allowed to be here" close code. */
    private static final CloseStatus SUSPENDED = CloseStatus.POLICY_VIOLATION.withReason("Account suspended");

    private record Live(WebSocketSession socket, Long userId, String username) {}

    private final ConcurrentHashMap<String, Live> sessions = new ConcurrentHashMap<>();
    /** Secondary index userId → sessionIds so closeAllFor / sessionIdsFor are O(user's tabs) not O(all sockets). */
    private final ConcurrentHashMap<Long, java.util.Set<String>> sessionsByUser = new ConcurrentHashMap<>();

    /**
     * Registered as a plain {@code WebSocketMessageBrokerConfigurer} bean rather than by editing
     * {@code WebSocketConfig}: Spring collects every configurer in the context, so the machinery for
     * a feature can live with the feature. The decorator only wraps lifecycle callbacks — it adds
     * nothing to the per-frame path.
     */
    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration.addDecoratorFactory(this);
    }

    @Override
    public WebSocketHandler decorate(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                sessions.put(session.getId(), new Live(session, null, null));
                super.afterConnectionEstablished(session);
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                var removed = sessions.remove(session.getId());
                if (removed != null && removed.userId() != null) {
                    unindexUserSession(removed.userId(), session.getId());
                }
                super.afterConnectionClosed(session, status);
            }
        };
    }

    /**
     * Tag a live socket with the account that owns it. Idempotent, and a no-op for a session that
     * has already gone away — the close callback is the only thing that removes entries, so a race
     * with a disconnect resolves as "not there, nothing to tag".
     */
    public void bind(String sessionId, Long userId) {
        bind(sessionId, userId, null);
    }

    /**
     * Tag a live socket with the account (and optionally domain handle) that owns it. Idempotent,
     * and a no-op for a session that has already gone away. Maintains {@link #sessionsByUser}
     * atomically inside {@code sessions.computeIfPresent} so a concurrent close cannot leak an
     * orphan session id into the index.
     */
    public void bind(String sessionId, Long userId, String username) {
        if (sessionId == null || userId == null) return;
        sessions.computeIfPresent(sessionId, (id, live) -> {
            var resolvedName = username != null ? username : live.username();
            if (userId.equals(live.userId()) && java.util.Objects.equals(resolvedName, live.username())) {
                return live;
            }
            if (live.userId() != null && !userId.equals(live.userId())) {
                unindexUserSession(live.userId(), sessionId);
            }
            sessionsByUser.compute(userId, (uid, set) -> {
                if (set == null) set = ConcurrentHashMap.newKeySet(2);
                set.add(sessionId);
                return set;
            });
            return new Live(live.socket(), userId, resolvedName);
        });
    }

    private void unindexUserSession(Long userId, String sessionId) {
        sessionsByUser.computeIfPresent(userId, (uid, set) -> {
            set.remove(sessionId);
            return set.isEmpty() ? null : set;
        });
    }

    /**
     * Close every open socket belonging to {@code userId} with {@link #SUSPENDED}. O(user's open tabs).
     */
    public int closeAllFor(Long userId) {
        return closeAllFor(userId, SUSPENDED);
    }

    /**
     * Close every open socket belonging to {@code userId} with the given {@link CloseStatus}
     * (e.g. {@link #SUSPENDED} on ban, or {@code CloseStatus.NORMAL} on logout).
     */
    public int closeAllFor(Long userId, CloseStatus status) {
        if (userId == null) return 0;
        var closeStatus = status != null ? status : SUSPENDED;
        var ids = sessionsByUser.get(userId);
        if (ids == null || ids.isEmpty()) return 0;
        int closed = 0;
        for (var sessionId : java.util.List.copyOf(ids)) {
            var live = sessions.get(sessionId);
            if (live == null || !userId.equals(live.userId())) continue;
            try {
                live.socket().close(closeStatus);
                closed++;
            } catch (Exception e) {
                log.warn("Could not close WebSocket session {} for user {}",
                        live.socket().getId(), userId, e);
            }
        }
        return closed;
    }

    /**
     * The STOMP session ids currently open for {@code userId} on this node, in O(user's tabs).
     */
    public java.util.Set<String> sessionIdsFor(Long userId) {
        if (userId == null) return java.util.Set.of();
        var ids = sessionsByUser.get(userId);
        return ids == null || ids.isEmpty() ? java.util.Set.of() : java.util.Set.copyOf(ids);
    }

    /**
     * All distinct non-null domain handles recorded across {@code userId}'s open sockets.
     * Returning every handle (not just the first) ensures a live username rename never causes
     * subscription revocation to miss an older session still registered under the previous handle.
     */
    public java.util.Set<String> usernamesFor(Long userId) {
        if (userId == null) return java.util.Set.of();
        var ids = sessionsByUser.get(userId);
        if (ids == null || ids.isEmpty()) return java.util.Set.of();
        var names = new java.util.HashSet<String>(2);
        for (var sessionId : ids) {
            var live = sessions.get(sessionId);
            if (live != null && live.username() != null) {
                names.add(live.username());
            }
        }
        return names.isEmpty() ? java.util.Set.of() : java.util.Set.copyOf(names);
    }

    /** How many sockets this process currently holds open. Diagnostics and tests. */
    public int liveSessionCount() {
        return sessions.size();
    }
}
