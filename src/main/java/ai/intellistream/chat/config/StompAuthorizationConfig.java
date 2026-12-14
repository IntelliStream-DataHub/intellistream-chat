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

package ai.intellistream.chat.config;

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.moderation.SuspendedSessionEvictor;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.messaging.simp.config.ChannelRegistration;

import java.security.Principal;
import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Authorize STOMP {@code SUBSCRIBE} frames so a connected user can only subscribe to channels
 * they're allowed to read. Without this, anyone with a valid handshake could
 * {@code SUBSCRIBE /topic/channels/{any-id}} and silently observe private channels.
 *
 * <p><b>The gate is an allow-list, in both directions.</b> A SUBSCRIBE is accepted only for a
 * destination named here — a room topic the user is a member of, or one of
 * {@link #OPEN_DESTINATIONS} — and refused otherwise, because the simple broker matches
 * subscriptions as Ant patterns and so treats {@code /topic/channels/*} or {@code /queue/**} as a
 * request for everything underneath. A SEND is accepted only under {@code /app/}, because a frame
 * addressed to the broker's own prefixes is fanned out to subscribers as it stands, without ever
 * reaching the handler that checks membership, renders the Markdown and stores the message.
 *
 * <p>The resolved {@link User} is cached on the STOMP session attributes on the {@code CONNECT}
 * frame; subsequent {@code SUBSCRIBE} frames read from the cache instead of going back through
 * {@link CurrentUser#resolve} (which provisions on first sight and writes a per-request
 * last-active stamp). Without the cache, a chatty client triggers a DB upsert per frame.
 *
 * <p><b>That cache is also why suspension is enforced here.</b> The cached {@code User} is a
 * snapshot taken at CONNECT, so its {@code suspended} flag is exactly as old as the connection —
 * on a session opened before the ban it says "fine" forever. Re-resolving per frame to find out
 * would reintroduce the query the cache exists to avoid, on the hottest path in the application, so
 * the check instead reads {@link SuspensionRegistry}: an in-memory set behind one volatile boolean,
 * which costs a single field read in the overwhelmingly common case where nobody is suspended at
 * all. Refusing the frame is the second half of the job — {@code BanService} closes the sockets
 * outright — and it is what covers frames already in flight when that happened.
 *
 * <p><b>Presence visibility (SEC-15) is intentionally workspace-wide.</b> Only
 * {@code /topic/channels/{id}} and {@code /topic/conversations/{id}} are membership-gated here;
 * {@code /topic/presence} and {@code /topic/users} are deliberately NOT — any authenticated user
 * may observe every user's online/offline transitions and custom status, matching the
 * Slack/Mattermost model this app follows. If a deployment needs presence scoped to shared
 * channels, gate those destinations and scope the broadcasts in PresenceEventListener /
 * PresenceRestController.
 */
@Configuration
@EnableWebSocketMessageBroker
public class StompAuthorizationConfig implements WebSocketMessageBrokerConfigurer {

    static final Pattern CHANNEL_TOPIC =
            Pattern.compile("^/topic/channels/(\\d+)(?:/[a-zA-Z0-9_-]+)?$");
    static final Pattern CONVERSATION_TOPIC =
            Pattern.compile("^/topic/conversations/(\\d+)(?:/[a-zA-Z0-9_-]+)?$");
    /** Where a client may SEND: the {@code @MessageMapping} handlers, and nothing else. */
    static final String APP_PREFIX = "/app/";
    /**
     * Destinations any signed-in user may subscribe to as they are: workspace-wide presence (see
     * the class note on SEC-15) and the caller's own user queues. {@code /user/queue/x} is resolved
     * by Spring to a queue private to the subscribing session, so the exact string is safe where a
     * direct {@code /queue/...} subscription is not. A new {@code convertAndSendToUser} or broadcast
     * destination has to be added here, or its subscribers are refused.
     */
    static final Set<String> OPEN_DESTINATIONS = Set.of(
            "/topic/presence",
            "/topic/users",
            "/user/queue/notices",
            "/user/queue/channel-alerts",
            "/user/queue/conversation-alerts",
            "/user/queue/calls");
    /**
     * Session-attribute key holding the domain {@code User} resolved once at CONNECT. Public
     * because the message handlers read it instead of re-resolving the principal per frame —
     * see {@code ChatWebSocketController.sessionUser}.
     */
    public static final String SESSION_USER_KEY = "intellistream.chatUser";
    private static final String SUBSCRIBE_BUDGET_KEY = "intellistream.subBudget";
    private static final String ACTIVE_SUBS_KEY = "intellistream.activeSubs";
    private static final int SUBSCRIBE_LIMIT_PER_MIN = 2000;
    /** Cross-session per-user subscribe cap so opening many sockets cannot multiply the budget. */
    static final int SUBSCRIBE_USER_LIMIT_PER_MIN = 4000;
    /** Maximum simultaneous live subscriptions on one STOMP session (bounds broker registry growth). */
    static final int MAX_ACTIVE_SUBSCRIPTIONS_PER_SESSION = 512;
    private static final long SUBSCRIBE_WINDOW_NANOS = java.time.Duration.ofMinutes(1).toNanos();

    /**
     * Per-session set of distinct live subscription ids so a client that never sends UNSUBSCRIBE
     * cannot grow {@code DefaultSubscriptionRegistry} unboundedly with ever-new subscription ids.
     * Note: server-side revocations dispatched via {@code StompSubscriptionSweeper} send synthetic
     * UNSUBSCRIBE frames without session attributes, so a server-revoked id still occupies one of
     * the {@link #MAX_ACTIVE_SUBSCRIPTIONS_PER_SESSION} slots until the client unsubscribes or
     * disconnects.
     */
    private static final class ActiveSubscriptions {
        private final java.util.Set<String> ids = new java.util.HashSet<>();

        synchronized boolean tryTrack(String subscriptionId) {
            if (ids.contains(subscriptionId)) {
                return true;
            }
            if (ids.size() >= MAX_ACTIVE_SUBSCRIPTIONS_PER_SESSION) {
                return false;
            }
            ids.add(subscriptionId);
            return true;
        }

        synchronized void untrack(String subscriptionId) {
            if (subscriptionId != null) {
                ids.remove(subscriptionId);
            }
        }

        synchronized void clear() {
            ids.clear();
        }
    }

    /**
     * Per-session sliding-window counter stored directly on STOMP session attributes instead of in
     * {@link RateLimiter}'s global map — avoids 100k transient CHM entries and post-disconnect
     * pruning scans; GC'd automatically the moment the socket closes.
     */
    private static final class SubscribeBudget {
        long windowStart = System.nanoTime();
        int prevCount;
        int currCount;

        synchronized boolean tryAcquire() {
            long now = System.nanoTime();
            long elapsed = now - windowStart;
            if (elapsed >= SUBSCRIBE_WINDOW_NANOS * 2) {
                windowStart = now;
                prevCount = 0;
                currCount = 0;
                elapsed = 0;
            } else if (elapsed >= SUBSCRIBE_WINDOW_NANOS) {
                windowStart += SUBSCRIBE_WINDOW_NANOS;
                prevCount = currCount;
                currCount = 0;
                elapsed = now - windowStart;
            }
            double weight = (double) (SUBSCRIBE_WINDOW_NANOS - elapsed) / (double) SUBSCRIBE_WINDOW_NANOS;
            if (currCount + prevCount * weight >= SUBSCRIBE_LIMIT_PER_MIN) {
                return false;
            }
            currCount++;
            return true;
        }
    }

    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final SuspensionRegistry suspensions;
    private final SuspendedSessionEvictor evictor;

    public StompAuthorizationConfig(ChannelService channelService,
                                    ConversationService conversationService,
                                    CurrentUser currentUser,
                                    RateLimiter rateLimiter,
                                    SuspensionRegistry suspensions,
                                    SuspendedSessionEvictor evictor) {
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.suspensions = suspensions;
        this.evictor = evictor;
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(inboundInterceptor());
    }

    /** The inbound gate. Package-visible so a test can hand it frames without a broker. */
    ChannelInterceptor inboundInterceptor() {
        return new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                var accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (accessor == null) return message;
                var command = accessor.getCommand();

                if (StompCommand.CONNECT.equals(command) || StompCommand.STOMP.equals(command)) {
                    // Resolve once at session start and cache on the session attributes; reuse the
                    // User already resolved during the WebSocket handshake when present so a
                    // reconnect does not pay two CurrentUser.resolve() lookups.
                    var principal = accessor.getUser();
                    var sessionAttrs = accessor.getSessionAttributes();
                    if (principal != null && sessionAttrs != null) {
                        User user;
                        if (sessionAttrs.get(SESSION_USER_KEY) instanceof User handshakeUser) {
                            if (suspensions.isSuspended(handshakeUser.getId()) || handshakeUser.isSuspended()) {
                                throw new AccountSuspendedException(handshakeUser.getUsername());
                            }
                            user = handshakeUser;
                        } else {
                            user = currentUser.resolve(principal);
                            sessionAttrs.put(SESSION_USER_KEY, user);
                        }
                        // Tie the socket to the account (and domain handle) so bans & revocations are O(1).
                        evictor.bind(accessor.getSessionId(), user.getId(), user.getUsername());
                    }
                    // How long the tab has been untouched, so that a reconnect is not mistaken
                    // for a person arriving. Read here because this is where the CONNECT frame's
                    // native headers are; consumed by PresenceEventListener off the session
                    // attributes, which the SessionConnectedEvent is published with.
                    if (sessionAttrs != null) {
                        sessionAttrs.put(ClientIdleHeader.SESSION_KEY, ClientIdleHeader.lastInputAt(
                                accessor.getFirstNativeHeader(ClientIdleHeader.HEADER), Instant.now()));
                    }
                    return message;
                }

                // Anything that would be routed as a message, whatever the frame calls itself. SEND
                // is the client's verb for it, but the broker decides by message type, and a frame a
                // client labels MESSAGE carries the same type — so the test is the type, not the verb.
                boolean isSend = SimpMessageType.MESSAGE.equals(accessor.getMessageType());
                boolean isSubscribe = StompCommand.SUBSCRIBE.equals(command);

                if (isSend || isSubscribe) {
                    refuseIfSuspended(accessor);
                }

                if (isSend) {
                    // A client speaks to the application, never to the broker. Without this a SEND
                    // to /topic/channels/{id} is relayed verbatim to every subscriber — a message
                    // nobody authorised, rendered or stored, under any author the sender cares to
                    // name — and a SEND to /user/{name}/queue/... lands in that person's own queue.
                    var dest = accessor.getDestination();
                    if (dest == null || !dest.startsWith(APP_PREFIX)) {
                        throw new AccessDeniedException("Messages are sent to " + APP_PREFIX + "** only");
                    }
                    return message;
                }

                if (StompCommand.UNSUBSCRIBE.equals(command)) {
                    var attrs = accessor.getSessionAttributes();
                    if (attrs != null && attrs.get(ACTIVE_SUBS_KEY) instanceof ActiveSubscriptions active) {
                        active.untrack(accessor.getSubscriptionId());
                    }
                    return message;
                }

                if (StompCommand.DISCONNECT.equals(command)) {
                    var attrs = accessor.getSessionAttributes();
                    if (attrs != null && attrs.get(ACTIVE_SUBS_KEY) instanceof ActiveSubscriptions active) {
                        active.clear();
                    }
                    return message;
                }

                if (!isSubscribe) {
                    return message;
                }
                var dest = accessor.getDestination();
                if (dest == null) {
                    throw new AccessDeniedException("SUBSCRIBE needs a destination");
                }
                var subscriptionId = accessor.getSubscriptionId();
                if (subscriptionId == null || subscriptionId.isBlank()) {
                    throw new AccessDeniedException("SUBSCRIBE needs a subscription id");
                }

                var sessionAttrs = accessor.getSessionAttributes();
                if (rateLimiter.isEnabled()) {
                    if (sessionAttrs != null) {
                        var budget = (SubscribeBudget) sessionAttrs.computeIfAbsent(
                                SUBSCRIBE_BUDGET_KEY, k -> new SubscribeBudget());
                        if (!budget.tryAcquire()) {
                            return null;
                        }
                    } else {
                        var sessionId = accessor.getSessionId();
                        if (sessionId != null
                                && !rateLimiter.tryAcquire(sessionId, "ws-subscribe",
                                        SUBSCRIBE_LIMIT_PER_MIN, java.time.Duration.ofMinutes(1))) {
                            return null;
                        }
                    }
                    var userRateKey = userRateLimitKey(accessor, sessionAttrs);
                    if (userRateKey != null
                            && !rateLimiter.tryAcquire(userRateKey, "ws-subscribe-user",
                                    SUBSCRIBE_USER_LIMIT_PER_MIN, java.time.Duration.ofMinutes(1))) {
                        return null;
                    }
                }

                // Deny by default. The broker matches subscriptions as Ant patterns, so a
                // destination this method does not recognise is not harmless: /topic/channels/* or
                // /topic/** is every room there is, and /queue/** is every user's private queue.
                // Only the exact destinations the application publishes to may be subscribed to.
                if (OPEN_DESTINATIONS.contains(dest)) {
                    trackSubscriptionOrThrow(sessionAttrs, subscriptionId);
                    return message;
                }

                boolean isChannel = dest.startsWith("/topic/channels/");
                boolean isConversation = !isChannel && dest.startsWith("/topic/conversations/");
                var matcher = isChannel ? CHANNEL_TOPIC.matcher(dest)
                        : isConversation ? CONVERSATION_TOPIC.matcher(dest) : null;
                if (matcher == null || !matcher.matches()) {
                    throw new AccessDeniedException("Not a destination that can be subscribed to");
                }

                var user = resolveCached(accessor);

                Long targetId;
                try { targetId = Long.parseLong(matcher.group(1)); }
                catch (IllegalArgumentException ex) {
                    throw new AccessDeniedException("Not a destination that can be subscribed to");
                }

                if (isChannel) {
                    var ch = channelService.requireByIdForMessaging(targetId);
                    channelService.requireMemberCached(ch, user);
                } else {
                    var conv = conversationService.requireByIdCached(targetId);
                    conversationService.requireMemberCached(conv, user);
                }
                trackSubscriptionOrThrow(sessionAttrs, subscriptionId);
                return message;
            }
        };
    }

    private static String userRateLimitKey(StompHeaderAccessor accessor,
                                           java.util.Map<String, Object> sessionAttrs) {
        if (sessionAttrs != null && sessionAttrs.get(SESSION_USER_KEY) instanceof User u) {
            return u.getId() != null ? "uid:" + u.getId() : "name:" + u.getUsername();
        }
        var principal = accessor.getUser();
        return principal != null ? "name:" + principal.getName() : null;
    }

    private static void trackSubscriptionOrThrow(java.util.Map<String, Object> sessionAttrs,
                                                 String subscriptionId) {
        if (sessionAttrs == null) return;
        var active = (ActiveSubscriptions) sessionAttrs.computeIfAbsent(
                ACTIVE_SUBS_KEY, k -> new ActiveSubscriptions());
        if (!active.tryTrack(subscriptionId)) {
            throw new AccessDeniedException("Too many active subscriptions on this session");
        }
    }

    private User resolveCached(StompHeaderAccessor accessor) {
        var sessionAttrs = accessor.getSessionAttributes();
        if (sessionAttrs != null) {
            var cached = sessionAttrs.get(SESSION_USER_KEY);
            if (cached instanceof User u) return u;
        }
        // CONNECT didn't fire (test harness, mid-deploy session that pre-existed the cache,
        // etc.) — fall back to resolving and stash for next time.
        Principal principal = accessor.getUser();
        if (principal == null) {
            throw new AccessDeniedException("Authentication required to subscribe");
        }
        var user = currentUser.resolve(principal);
        if (sessionAttrs != null) {
            sessionAttrs.put(SESSION_USER_KEY, user);
        }
        // Same binding as the CONNECT branch, for the session that got here without one — a socket
        // this interceptor has authorised must be a socket a ban can close.
        evictor.bind(accessor.getSessionId(), user.getId(), user.getUsername());
        return user;
    }

    /**
     * Refuse a frame from an account suspended since this session connected.
     *
     * <p>The volatile read comes first and short-circuits the whole check when nobody is suspended,
     * which is the state this branch is in on every frame of a healthy deployment — the session
     * attribute lookup below is not on that path.
     *
     * <p>Throwing rather than dropping the frame: the sender's client is about to be disconnected
     * anyway, and an ERROR frame naming the reason is a great deal easier to diagnose than a client
     * whose messages silently stop arriving. The exception is an {@code AccessDeniedException},
     * which is what this interceptor already throws to refuse a subscription.
     */
    private void refuseIfSuspended(StompHeaderAccessor accessor) {
        if (!suspensions.anySuspended()) return;
        var sessionAttrs = accessor.getSessionAttributes();
        if (sessionAttrs == null) return;
        // Only the cached user is consulted. A session with no cached user has not completed
        // CONNECT, and the resolve that gives it one checks the database itself.
        if (sessionAttrs.get(SESSION_USER_KEY) instanceof User user
                && suspensions.isSuspended(user.getId())) {
            throw new AccountSuspendedException(user.getUsername());
        }
    }
}
