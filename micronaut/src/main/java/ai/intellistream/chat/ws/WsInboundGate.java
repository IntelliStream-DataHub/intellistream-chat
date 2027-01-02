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

package ai.intellistream.chat.ws;

import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.UnauthenticatedException;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Inbound WebSocket authorization and rate-limiting gate preserving every PR #38 invariant from
 * Spring's {@code StompAuthorizationConfig} plus strict multi-tenant isolation:
 * <ul>
 *   <li>Deny-by-default destination allow-list (exact {@link #OPEN_DESTINATIONS} + numeric
 *       channel/conversation topics; wildcards, arbitrary {@code /queue/**}, oversized
 *       subscription strings, and non-{@code /app/} sends are always rejected).</li>
 *   <li>Partitions tenant-wide open topics ({@code /topic/presence}, {@code /topic/users}) under
 *       {@code tenant:{tenantId}:{dest}} and user queues under {@code user:{userId}:{dest}}.</li>
 *   <li>Lock-free {@link SuspensionRegistry} check by tenant-scoped {@code userId} AND credential
 *       expiration check ({@link WsHub#isPastHardExpiry(WsClient, long)}) on every {@code sub} and
 *       {@code send}, closing suspended or expired sockets immediately with 1008 Policy Violation.</li>
 *   <li>Per-session subscribe budget ({@code 2000/min}, inline on {@link WsClient}) AND
 *       cross-session tenant-scoped per-user subscribe budget ({@code 4000/min}, keyed by
 *       {@code user.rateLimitKey()} in {@link RateLimiter}).</li>
 *   <li>Per-session active subscription cap ({@code 512}) properly decremented on {@code unsub}
 *       and server-side revocation.</li>
 *   <li>Revocation-race guard: captures {@link WsHub#revocationVersion()} before membership
 *       authorization and re-verifies membership if a revocation landed before {@link WsHub#subscribe}
 *       completed, preventing kicked users from retaining a live subscription.</li>
 * </ul>
 */
@Singleton
public class WsInboundGate {

    public static final Pattern CHANNEL_TOPIC =
            Pattern.compile("^/topic/channels/(\\d+)(?:/[a-zA-Z0-9_-]+)?$");
    public static final Pattern CONVERSATION_TOPIC =
            Pattern.compile("^/topic/conversations/(\\d+)(?:/[a-zA-Z0-9_-]+)?$");
    public static final String APP_PREFIX = "/app/";
    public static final int SUBSCRIBE_USER_LIMIT_PER_MIN = 4000;
    public static final int MAX_SUBSCRIPTION_STRING_LEN = 128;
    private static final Duration SUBSCRIBE_WINDOW = Duration.ofMinutes(1);

    public static final Set<String> OPEN_DESTINATIONS = Set.of(
            "/topic/presence",
            "/topic/users",
            "/user/queue/notices",
            "/user/queue/channel-alerts",
            "/user/queue/conversation-alerts",
            "/user/queue/calls");

    private final WsHub hub;
    private final WsRoomAuthorizer authorizer;
    private final RateLimiter rateLimiter;
    private final SuspensionRegistry suspensions;
    private final List<WsAppHandler> appHandlers;

    public WsInboundGate(WsHub hub,
                         WsRoomAuthorizer authorizer,
                         RateLimiter rateLimiter,
                         SuspensionRegistry suspensions,
                         List<WsAppHandler> appHandlers) {
        this.hub = hub;
        this.authorizer = authorizer;
        this.rateLimiter = rateLimiter;
        this.suspensions = suspensions;
        this.appHandlers = appHandlers;
    }

    public void handleSubscribe(WsClient client, WsFrame frame) {
        refuseIfSuspended(client);
        refuseIfExpired(client);

        String dest = frame.dest();
        if (dest == null || dest.isBlank()) {
            throw new AccessDeniedException("Subscribe requires a destination");
        }
        if (dest.length() > MAX_SUBSCRIPTION_STRING_LEN) {
            throw new AccessDeniedException("Destination exceeds maximum length");
        }
        String subId = (frame.id() != null && !frame.id().isBlank()) ? frame.id() : dest;
        if (subId.length() > MAX_SUBSCRIPTION_STRING_LEN) {
            throw new AccessDeniedException("Subscription id exceeds maximum length");
        }

        if (rateLimiter.isEnabled()) {
            if (!client.tryAcquireSubscribeBudget()) {
                throw new RateLimitExceededException("Subscribe rate limit exceeded");
            }
            String userKey = userRateLimitKey(client);
            if (!rateLimiter.tryAcquire(userKey, "ws-subscribe-user", SUBSCRIBE_USER_LIMIT_PER_MIN, SUBSCRIBE_WINDOW)) {
                throw new RateLimitExceededException("User subscribe rate limit exceeded");
            }
        }

        String internalDest;
        boolean roomScoped = false;
        boolean isChannel = false;
        long targetId = -1L;
        long revVersionBeforeAuth = hub.revocationVersion();

        if (OPEN_DESTINATIONS.contains(dest)) {
            internalDest = WsHub.resolveInternalDest(client, dest);
        } else {
            isChannel = dest.startsWith("/topic/channels/");
            boolean isConversation = !isChannel && dest.startsWith("/topic/conversations/");
            var matcher = isChannel ? CHANNEL_TOPIC.matcher(dest)
                    : isConversation ? CONVERSATION_TOPIC.matcher(dest) : null;
            if (matcher == null || !matcher.matches()) {
                throw new AccessDeniedException("Not a destination that can be subscribed to");
            }
            try {
                targetId = Long.parseLong(matcher.group(1));
            } catch (NumberFormatException ex) {
                throw new AccessDeniedException("Not a destination that can be subscribed to");
            }
            if (isChannel) {
                authorizer.requireChannelRead(targetId, client.user());
            } else {
                authorizer.requireConversationRead(targetId, client.user());
            }
            roomScoped = true;
            internalDest = dest;
        }

        var status = hub.subscribe(client, subId, internalDest);
        if (status == WsClient.TrackStatus.CAP_EXCEEDED) {
            throw new AccessDeniedException("Too many active subscriptions on this session");
        }
        if (status == WsClient.TrackStatus.CLOSED) {
            return;
        }

        // If a revocation landed between authorization and hub.subscribe(), re-check membership
        // and fail closed on ANY error (including DB/Hikari timeouts) by rolling back the sub.
        if (roomScoped && hub.revocationVersion() != revVersionBeforeAuth) {
            try {
                if (isChannel) {
                    authorizer.requireChannelRead(targetId, client.user());
                } else {
                    authorizer.requireConversationRead(targetId, client.user());
                }
            } catch (Throwable t) {
                hub.unsubscribe(client, subId, internalDest);
                throw t;
            }
        }

        if (Boolean.TRUE.equals(frame.ack())) {
            hub.sendTextOrEvict(client, WsHub.buildAckFrame(subId));
        }
    }

    public void handleUnsubscribe(WsClient client, WsFrame frame) {
        String dest = frame.dest();
        String internalDest = dest == null ? null : WsHub.resolveInternalDest(client, dest);
        hub.unsubscribe(client, frame.id(), internalDest);
    }

    public @Nullable WsAppHandler resolveSendHandler(WsClient client, WsFrame frame) {
        refuseIfSuspended(client);
        refuseIfExpired(client);
        String dest = frame.dest();
        if (dest == null || !dest.startsWith(APP_PREFIX)) {
            throw new AccessDeniedException("Messages are sent to " + APP_PREFIX + "** only");
        }
        for (WsAppHandler handler : appHandlers) {
            if (handler.supports(dest)) {
                return handler;
            }
        }
        throw new AccessDeniedException("Unsupported send destination");
    }

    public void executeSend(WsClient client, WsAppHandler handler, WsFrame frame) {
        refuseIfSuspended(client);
        refuseIfExpired(client);
        handler.handle(client, frame.dest(), frame.body());
    }

    public boolean requiresBlockingForSubscribe(@Nullable String dest) {
        return dest != null && !OPEN_DESTINATIONS.contains(dest)
                && (dest.startsWith("/topic/channels/") || dest.startsWith("/topic/conversations/"));
    }

    private void refuseIfSuspended(WsClient client) {
        if (!suspensions.anySuspended()) {
            return;
        }
        if (suspensions.isSuspendedUserId(client.userId())) {
            hub.closeAllForUser(client.userId(), WsHub.SUSPENDED_CLOSE);
            throw new AccountSuspendedException(client.username());
        }
    }

    /**
     * Enforces bounded WebSocket lifetimes (Bearer JWT {@code exp}, API key expiry, or browser
     * OIDC refresh window) on every inbound {@code sub}/{@code send}, closing only this expired
     * socket with {@link WsHub#TOKEN_EXPIRED_CLOSE} so newer tabs/keys for the user remain alive.
     *
     * <p>Stateless Bearer JWT and API-key sockets hard-expire immediately with zero grace.
     * Browser OIDC sockets trigger asynchronous in-place revalidation ahead of deadline and
     * hard-expire if the lease is not extended within {@link WsHub#REVALIDATION_GRACE_MS}.
     */
    private void refuseIfExpired(WsClient client) {
        long nowMs = System.currentTimeMillis();
        if (hub.canRevalidateInPlace(client)) {
            hub.triggerRevalidationIfDue(client, nowMs);
        }
        if (hub.isPastHardExpiry(client, nowMs)) {
            hub.unregister(client);
            client.closeAndForceDrop(WsHub.TOKEN_EXPIRED_CLOSE);
            throw new UnauthenticatedException("WebSocket token expired");
        }
    }

    static String userRateLimitKey(WsClient client) {
        return client.user().rateLimitKey();
    }
}
