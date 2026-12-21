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

import ai.intellistream.chat.config.SecurityHeadersFilter;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.UnauthenticatedException;
import ai.intellistream.chat.service.PresenceService;
import ai.intellistream.chat.service.PresenceTracker;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.server.netty.NettyHttpRequest;
import io.micronaut.json.JsonMapper;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.websocket.CloseReason;
import io.micronaut.websocket.WebSocketSession;
import io.micronaut.websocket.annotation.OnClose;
import io.micronaut.websocket.annotation.OnError;
import io.micronaut.websocket.annotation.OnMessage;
import io.micronaut.websocket.annotation.OnOpen;
import io.micronaut.websocket.annotation.ServerWebSocket;
import io.netty.channel.Channel;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Instant;
import java.util.concurrent.ExecutorService;

/**
 * Native JSON-over-WebSocket endpoint on Netty ({@code /ws}).
 *
 * <p>Security & ordering invariants:
 * <ul>
 *   <li>Requires authenticated upgrade via Micronaut Security ({@code SESSION}, API key, or Bearer JWT).</li>
 *   <li>Enforces strict same-origin {@code Origin} validation (scheme + host + port) against CSWSH.</li>
 *   <li>Resolves the domain {@link User} once in {@link #onOpen} on virtual threads
 *       ({@code @ExecuteOn(TaskExecutors.BLOCKING)}; Micronaut's {@code NettyServerWebSocketHandler}
 *       buffers up to 256 early inbound frames while {@code @OnOpen} completes).</li>
 *   <li>Serializes {@code sub}, {@code unsub}, and blocking {@code send} per client on a bounded
 *       FIFO queue (512 pending {@code sub}/{@code unsub}, 64 pending blocking {@code send} counted
 *       independently) so {@code unsub} can never overtake an earlier in-flight {@code sub}.</li>
 * </ul>
 */
@ServerWebSocket("/ws")
@Secured(SecurityRule.IS_AUTHENTICATED)
public class WsEndpoint {

    private static final Logger log = LoggerFactory.getLogger(WsEndpoint.class);
    private static final String PONG_FRAME = "{\"op\":\"pong\"}";
    private static final long MAX_IDLE_MS = 7L * 24 * 60 * 60 * 1000;
    private static final CloseReason ORIGIN_DENIED = new CloseReason(1008, "Origin not allowed");

    private final CurrentUser currentUser;
    private final SuspensionRegistry suspensions;
    private final WsHub hub;
    private final WsInboundGate gate;
    private final JsonMapper jsonMapper;
    private final ExecutorService blockingExecutor;
    private final @Nullable PresenceTracker presenceTracker;
    private final @Nullable PresenceService presenceService;
    private final @Nullable PresenceBroadcaster presenceBroadcaster;
    private final @Nullable PresenceSweepScheduler presenceSweepScheduler;

    @Inject
    public WsEndpoint(CurrentUser currentUser,
                      SuspensionRegistry suspensions,
                      WsHub hub,
                      WsInboundGate gate,
                      JsonMapper jsonMapper,
                      @Named(TaskExecutors.BLOCKING) ExecutorService blockingExecutor,
                      @Nullable PresenceTracker presenceTracker,
                      @Nullable PresenceService presenceService,
                      @Nullable PresenceBroadcaster presenceBroadcaster,
                      @Nullable PresenceSweepScheduler presenceSweepScheduler) {
        this.currentUser = currentUser;
        this.suspensions = suspensions;
        this.hub = hub;
        this.gate = gate;
        this.jsonMapper = jsonMapper;
        this.blockingExecutor = blockingExecutor;
        this.presenceTracker = presenceTracker;
        this.presenceService = presenceService;
        this.presenceBroadcaster = presenceBroadcaster;
        this.presenceSweepScheduler = presenceSweepScheduler;
        if (presenceBroadcaster != null) {
            hub.setOfflineListener(client -> {
                if (presenceSweepScheduler != null) {
                    presenceSweepScheduler.clearAnnounced(client.username());
                }
                presenceBroadcaster.publish(client.username());
            });
        }
    }

    public WsEndpoint(CurrentUser currentUser,
                      SuspensionRegistry suspensions,
                      WsHub hub,
                      WsInboundGate gate,
                      JsonMapper jsonMapper,
                      ExecutorService blockingExecutor) {
        this(currentUser, suspensions, hub, gate, jsonMapper, blockingExecutor, null, null, null, null);
    }

    @OnOpen
    @ExecuteOn(TaskExecutors.BLOCKING)
    public void onOpen(WebSocketSession session, HttpRequest<?> request) {
        if (!isOriginAllowed(request)) {
            session.close(ORIGIN_DENIED);
            return;
        }
        Authentication auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class)
                .orElse(null);
        User user;
        try {
            user = currentUser.resolve(auth);
        } catch (AccountSuspendedException ex) {
            session.close(WsHub.SUSPENDED_CLOSE);
            return;
        } catch (UnauthenticatedException | AccessDeniedException ex) {
            session.close(new CloseReason(1008, "Authentication required"));
            return;
        }
        if (user.id() == null || suspensions.isSuspended(user.id())) {
            session.close(WsHub.SUSPENDED_CLOSE);
            return;
        }
        Channel nettyChannel = (request instanceof NettyHttpRequest<?> nettyReq)
                ? nettyReq.getChannelHandlerContext().channel()
                : null;
        if (!session.isOpen() || (nettyChannel != null && !nettyChannel.isActive())) {
            return;
        }
        Instant lastInputAt = parseIdleInstant(request.getParameters().get("idleMs"));
        Instant now = Instant.now();
        boolean wasIdle = presenceTracker != null && presenceService != null
                && presenceTracker.isIdle(user.username(), presenceService.awayThreshold(), now);
        WsClient client = new WsClient(session, nettyChannel, user, lastInputAt);
        boolean cameOnline = hub.register(client);
        // Guard against a concurrent close that fired onClose before register() completed.
        if (!session.isOpen() || (nettyChannel != null && !nettyChannel.isActive())) {
            hub.unregister(client);
            return;
        }
        boolean nowActive = presenceTracker == null || presenceService == null
                || !presenceTracker.isIdle(user.username(), presenceService.awayThreshold(), now);
        if ((cameOnline || (wasIdle && nowActive)) && presenceBroadcaster != null) {
            if (presenceSweepScheduler != null) {
                presenceSweepScheduler.clearAnnounced(user.username());
            }
            presenceBroadcaster.publish(user.username());
        }
        log.debug("WS session {} opened for user={} on thread={} (virtual={})",
                session.getId(), user.username(), Thread.currentThread().getName(), Thread.currentThread().isVirtual());
    }

    @OnMessage(maxPayloadLength = 65536)
    public void onMessage(String message, WebSocketSession session) {
        WsClient client = hub.findBySessionId(session.getId());
        if (client == null) {
            return;
        }
        client.touchInbound();
        WsFrame frame;
        try {
            frame = jsonMapper.readValue(message, WsFrame.class);
        } catch (Exception ex) {
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("bad_request", "Malformed JSON frame"));
            return;
        }
        if (frame == null || frame.op() == null) {
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("bad_request", "Missing frame op"));
            return;
        }
        switch (frame.op()) {
            case "ping" -> hub.sendTextOrEvict(client, PONG_FRAME);
            case "hello" -> {
                if (frame.idleMs() != null) {
                    client.updateLastInputAt(clampIdle(frame.idleMs()));
                }
            }
            case "unsub" -> {
                if ((frame.dest() != null && frame.dest().length() > WsInboundGate.MAX_SUBSCRIPTION_STRING_LEN)
                        || (frame.id() != null && frame.id().length() > WsInboundGate.MAX_SUBSCRIPTION_STRING_LEN)) {
                    hub.sendTextOrEvict(client, WsHub.buildErrorFrame("forbidden", "Invalid unsubscribe target"));
                    return;
                }
                WsFrame slim = new WsFrame("unsub", frame.id(), frame.dest(), null, null, null);
                if (!client.runInlineOrEnqueueSerial(blockingExecutor, () -> gate.handleUnsubscribe(client, slim),
                        WsClient.MAX_PENDING_SUB_TASKS)) {
                    hub.evictSlowConsumer(client);
                }
            }
            case "sub" -> {
                // Validate string lengths and drop any unused body BEFORE enqueueing so 512 queued
                // subscribe frames can never pin megabytes of payload memory on one socket.
                if (frame.dest() == null || frame.dest().isBlank()
                        || frame.dest().length() > WsInboundGate.MAX_SUBSCRIPTION_STRING_LEN
                        || (frame.id() != null && frame.id().length() > WsInboundGate.MAX_SUBSCRIPTION_STRING_LEN)) {
                    hub.sendTextOrEvict(client, WsHub.buildErrorFrame("forbidden", "Invalid subscription target"));
                    return;
                }
                WsFrame slim = new WsFrame("sub", frame.id(), frame.dest(), frame.ack(), null, null);
                boolean queued;
                if (gate.requiresBlockingForSubscribe(slim.dest())) {
                    queued = client.enqueueSerialSub(blockingExecutor, () -> dispatchSubscribe(client, slim));
                } else {
                    queued = client.runInlineOrEnqueueSerial(blockingExecutor, () -> dispatchSubscribe(client, slim),
                            WsClient.MAX_PENDING_SUB_TASKS);
                }
                if (!queued) {
                    hub.evictSlowConsumer(client);
                }
            }
            case "send" -> {
                WsAppHandler handler;
                try {
                    handler = gate.resolveSendHandler(client, frame);
                } catch (Throwable t) {
                    sendFrameError(client, t);
                    return;
                }
                if (handler == null) {
                    return;
                }
                if (handler.isBlocking()) {
                    if (!client.enqueueSerialSend(blockingExecutor, () -> dispatchSend(client, handler, frame))) {
                        hub.evictSlowConsumer(client);
                    }
                } else {
                    dispatchSend(client, handler, frame);
                }
            }
            default -> hub.sendTextOrEvict(client, WsHub.buildErrorFrame("bad_request", "Unknown op"));
        }
    }

    @OnClose
    public void onClose(WebSocketSession session) {
        hub.unregister(hub.findBySessionId(session.getId()));
    }

    @OnError
    public void onError(WebSocketSession session, Throwable error) {
        log.debug("WebSocket error on session {}: {}", session.getId(), error.getMessage());
        hub.unregister(hub.findBySessionId(session.getId()));
        try {
            if (session.isOpen()) {
                session.close(CloseReason.INTERNAL_ERROR);
            }
        } catch (Exception ignored) {
            // Already closed.
        }
    }

    private void dispatchSubscribe(WsClient client, WsFrame frame) {
        try {
            gate.handleSubscribe(client, frame);
        } catch (Throwable t) {
            sendFrameError(client, t);
        }
    }

    private void dispatchSend(WsClient client, WsAppHandler handler, WsFrame frame) {
        try {
            gate.executeSend(client, handler, frame);
        } catch (Throwable t) {
            sendFrameError(client, t);
        }
    }

    private void sendFrameError(WsClient client, Throwable t) {
        if (t instanceof AccountSuspendedException) {
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("suspended", "Account suspended"));
        } else if (t instanceof RateLimitExceededException) {
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("rate_limited", t.getMessage()));
        } else if (t instanceof AccessDeniedException) {
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("forbidden", t.getMessage()));
        } else if (t instanceof ResourceNotFoundException) {
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("not_found", t.getMessage()));
        } else {
            log.warn("Unhandled WebSocket error for user {}: {}", client.username(), t.getMessage());
            hub.sendTextOrEvict(client, WsHub.buildErrorFrame("internal_error", "Internal error"));
        }
    }

    static boolean isOriginAllowed(HttpRequest<?> request) {
        String origin = request.getHeaders().get(HttpHeaders.ORIGIN);
        if (origin == null || origin.isBlank()) {
            return true;
        }
        URI originUri;
        try {
            originUri = URI.create(origin.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        String originScheme = originUri.getScheme();
        String originHost = originUri.getHost();
        if (originScheme == null || originHost == null
                || (!"http".equalsIgnoreCase(originScheme) && !"https".equalsIgnoreCase(originScheme))) {
            return false;
        }
        boolean expectedHttps = SecurityHeadersFilter.isEffectivelyHttps(request);
        if (expectedHttps && !"https".equalsIgnoreCase(originScheme)) {
            return false;
        }
        String rawHostHeader = null;
        if (SecurityHeadersFilter.isTrustedProxyAddress(request.getRemoteAddress())) {
            rawHostHeader = request.getHeaders().get("X-Forwarded-Host");
            if (rawHostHeader != null && rawHostHeader.contains(",")) {
                rawHostHeader = rawHostHeader.substring(0, rawHostHeader.indexOf(',')).trim();
            }
        }
        if (rawHostHeader == null || rawHostHeader.isBlank()) {
            rawHostHeader = request.getHeaders().get(HttpHeaders.HOST);
        }
        if (rawHostHeader == null || rawHostHeader.isBlank()) {
            return false;
        }
        URI expectedUri;
        try {
            expectedUri = URI.create((expectedHttps ? "https://" : "http://") + rawHostHeader.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (expectedUri.getHost() == null || !originHost.equalsIgnoreCase(expectedUri.getHost())) {
            return false;
        }
        int originPort = effectivePort(originScheme, originUri.getPort());
        int expectedPort = effectivePort(expectedHttps ? "https" : "http", expectedUri.getPort());
        return originPort == expectedPort;
    }

    private static int effectivePort(String scheme, int port) {
        if (port > 0) return port;
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }

    private static Instant parseIdleInstant(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return Instant.now();
        }
        try {
            return clampIdle(Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return Instant.now();
        }
    }

    private static Instant clampIdle(long idleMs) {
        long clamped = Math.max(0L, Math.min(idleMs, MAX_IDLE_MS));
        return Instant.now().minusMillis(clamped);
    }
}
