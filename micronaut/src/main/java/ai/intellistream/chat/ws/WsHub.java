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

import ai.intellistream.chat.service.PresenceTracker;
import io.micronaut.json.JsonMapper;
import io.micronaut.scheduling.annotation.Scheduled;
import io.micronaut.websocket.CloseReason;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * High-throughput, O(1) Netty WebSocket session and subscription hub replacing Spring's STOMP
 * simple broker, {@code DefaultSubscriptionRegistry}, {@code SimpUserRegistry},
 * {@code SuspendedSessionEvictor}, and STOMP subscription revokers in a single compact registry.
 *
 * <p>Back-pressure semantics: when a client exceeds Netty's 512 KiB write-buffer watermark on any
 * durable destination (anything other than ephemeral {@code /typing}), the server unregisters and
 * closes the socket with {@link #SLOW_CONSUMER_CLOSE} (1013) so the client detects disconnect,
 * reconnects, and runs its missed-message backfill rather than silently losing messages.
 */
@Singleton
public class WsHub {

    private static final Logger log = LoggerFactory.getLogger(WsHub.class);
    public static final CloseReason SUSPENDED_CLOSE = new CloseReason(1008, "Account suspended");
    public static final CloseReason SLOW_CONSUMER_CLOSE = new CloseReason(1013, "Slow consumer");
    public static final CloseReason IDLE_TIMEOUT_CLOSE = new CloseReason(1001, "Idle timeout");
    static final long READ_IDLE_TIMEOUT_NANOS = Duration.ofSeconds(75).toNanos();

    private final JsonMapper jsonMapper;
    private final @Nullable PresenceTracker presenceTracker;
    private volatile @Nullable Consumer<WsClient> offlineListener;
    private volatile @Nullable Consumer<WsClient> sessionClosedListener;

    private final ConcurrentHashMap<String, WsClient> clientsBySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<WsClient>> clientsByUserId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> userIdByUsername = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<WsClient>> subscribersByDest = new ConcurrentHashMap<>();
    private final AtomicLong revocationVersion = new AtomicLong();
    private final LongAdder droppedSlowConsumerFrames = new LongAdder();
    private final LongAdder slowConsumerEvictions = new LongAdder();

    @Inject
    public WsHub(JsonMapper jsonMapper, PresenceTracker presenceTracker) {
        this.jsonMapper = jsonMapper;
        this.presenceTracker = presenceTracker;
    }

    public WsHub(JsonMapper jsonMapper) {
        this(jsonMapper, null);
    }

    /** Registers a callback invoked once whenever any removal path transitions a user offline. */
    public void setOfflineListener(@Nullable Consumer<WsClient> listener) {
        this.offlineListener = listener;
    }

    /** Registers a callback invoked once whenever an individual WebSocket session closes. */
    public void setSessionClosedListener(@Nullable Consumer<WsClient> listener) {
        this.sessionClosedListener = listener;
    }

    public long revocationVersion() {
        return revocationVersion.get();
    }

    /**
     * Registers a live client and updates {@link PresenceTracker} atomically under {@code client}
     * so a concurrent close/unregister can never leave a ghost online entry in {@link PresenceTracker}.
     */
    public boolean register(WsClient client) {
        synchronized (client) {
            if (client.isClosed()) {
                return false;
            }
            clientsBySessionId.put(client.sessionId(), client);
            if (client.userId() >= 0) {
                clientsByUserId.compute(client.userId(), (uid, set) -> {
                    if (set == null) {
                        set = ConcurrentHashMap.newKeySet(2);
                    }
                    set.add(client);
                    return set;
                });
                if (client.username() != null && !client.username().isBlank()) {
                    userIdByUsername.put(client.username(), client.userId());
                }
            }
            return presenceTracker != null
                    && presenceTracker.connect(client.username(), client.sessionId(), client.lastInputAt());
        }
    }

    /**
     * Unregisters a live client, idempotently removes its session from {@link PresenceTracker}, and
     * notifies {@link #offlineListener} whenever this removal transitioned the user offline (covers
     * client closes, server evictions, read-idle sweeps, and bans uniformly from one place).
     */
    public boolean unregister(@Nullable WsClient client) {
        if (client == null) return false;
        boolean removed;
        boolean wentOffline;
        synchronized (client) {
            removed = clientsBySessionId.remove(client.sessionId(), client);
            if (client.userId() >= 0) {
                clientsByUserId.computeIfPresent(client.userId(), (uid, set) -> {
                    set.remove(client);
                    if (set.isEmpty()) {
                        if (client.username() != null) {
                            userIdByUsername.remove(client.username(), uid);
                        }
                        return null;
                    }
                    return set;
                });
            }
            Set<String> drained = client.markClosedAndDrainDestinations();
            for (String dest : drained) {
                removeSubscriber(dest, client);
            }
            wentOffline = presenceTracker != null
                    && presenceTracker.disconnect(client.username(), client.sessionId());
        }
        if (removed) {
            var closedListener = sessionClosedListener;
            if (closedListener != null) {
                try {
                    closedListener.accept(client);
                } catch (Throwable t) {
                    log.debug("Session-closed listener error for session {}: {}", client.sessionId(), t.getMessage());
                }
            }
        }
        if (wentOffline) {
            var listener = offlineListener;
            if (listener != null) {
                try {
                    listener.accept(client);
                } catch (Throwable t) {
                    log.debug("Offline listener error for user {}: {}", client.username(), t.getMessage());
                }
            }
        }
        return wentOffline;
    }

    public @Nullable WsClient findBySessionId(String sessionId) {
        return sessionId == null ? null : clientsBySessionId.get(sessionId);
    }

    /**
     * Subscribes {@code client} to {@code internalDest} under {@code subId}, enforcing the
     * per-session active subscription cap and synchronizing against concurrent close/untrack so
     * hub state and per-client state can never diverge.
     */
    public WsClient.TrackStatus subscribe(WsClient client, String subId, String internalDest) {
        synchronized (client) {
            var res = client.trackSubscription(subId, internalDest);
            if (res.status() != WsClient.TrackStatus.OK) {
                return res.status();
            }
            if (res.droppedPreviousDest() != null) {
                removeSubscriber(res.droppedPreviousDest(), client);
            }
            if (res.newlySubscribed()) {
                subscribersByDest.compute(internalDest, (d, set) -> {
                    if (set == null) {
                        set = ConcurrentHashMap.newKeySet(4);
                    }
                    set.add(client);
                    return set;
                });
            }
            return WsClient.TrackStatus.OK;
        }
    }

    public void unsubscribe(WsClient client, @Nullable String subId, @Nullable String internalDest) {
        synchronized (client) {
            List<String> dropped = client.untrack(subId, internalDest);
            for (String dest : dropped) {
                removeSubscriber(dest, client);
            }
        }
    }

    /**
     * Sends a single-client frame (e.g. {@code ack}, {@code err}, {@code pong}) and evicts the
     * socket with {@link #SLOW_CONSUMER_CLOSE} (1013) if its outbound buffer is full.
     */
    public void sendTextOrEvict(WsClient client, String json) {
        if (client.sendText(json) == WsClient.WriteResult.UNWRITABLE) {
            evictSlowConsumer(client);
        }
    }

    public int broadcast(String dest, Object payload) {
        Set<WsClient> subs = subscribersByDest.get(dest);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, dest, serializePayload(payload));
    }

    public int broadcastRawJson(String dest, String rawBodyJson) {
        Set<WsClient> subs = subscribersByDest.get(dest);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, dest, rawBodyJson);
    }

    public int sendToUser(long userId, String userQueueDest, Object payload) {
        String internalKey = userQueueInternalKey(userId, userQueueDest);
        Set<WsClient> subs = subscribersByDest.get(internalKey);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, userQueueDest, serializePayload(payload));
    }

    public int sendRawJsonToUser(long userId, String userQueueDest, String rawBodyJson) {
        String internalKey = userQueueInternalKey(userId, userQueueDest);
        Set<WsClient> subs = subscribersByDest.get(internalKey);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, userQueueDest, rawBodyJson);
    }

    public int sendToUsername(String username, String userQueueDest, Object payload) {
        if (username == null) return 0;
        Long userId = userIdByUsername.get(username);
        return userId == null ? 0 : sendToUser(userId, userQueueDest, payload);
    }

    public int sendRawJsonToUsername(String username, String userQueueDest, String rawBodyJson) {
        if (username == null) return 0;
        Long userId = userIdByUsername.get(username);
        return userId == null ? 0 : sendRawJsonToUser(userId, userQueueDest, rawBodyJson);
    }

    /**
     * Fans out a single pre-serialized user-queue payload to multiple usernames using ONE shared
     * pooled direct {@link ByteBuf} (zero-copy {@code retainedDuplicate()} across every online
     * recipient's socket, and zero allocation if no recipient is subscribed).
     */
    public int sendRawJsonToUsernames(Collection<String> usernames, String userQueueDest, String rawBodyJson) {
        if (usernames == null || usernames.isEmpty()) return 0;
        boolean ephemeral = isEphemeralDestination(userQueueDest);
        String wireFrame = null;
        ByteBuf sharedBuf = null;
        int delivered = 0;
        List<WsClient> slowClients = null;
        try {
            for (String username : usernames) {
                if (username == null) continue;
                Long userId = userIdByUsername.get(username);
                if (userId == null) continue;
                Set<WsClient> subs = subscribersByDest.get(userQueueInternalKey(userId, userQueueDest));
                if (subs == null || subs.isEmpty()) continue;
                if (sharedBuf == null) {
                    wireFrame = buildEventWireFrame(userQueueDest, rawBodyJson);
                    sharedBuf = encodeDirectWireFrame(wireFrame);
                }
                for (WsClient client : subs) {
                    var result = client.writeSharedFrame(sharedBuf, wireFrame);
                    if (result == WsClient.WriteResult.WRITTEN) {
                        delivered++;
                    } else if (result == WsClient.WriteResult.UNWRITABLE) {
                        droppedSlowConsumerFrames.increment();
                        if (!ephemeral) {
                            if (slowClients == null) {
                                slowClients = new ArrayList<>(2);
                            }
                            slowClients.add(client);
                        }
                    }
                }
            }
        } finally {
            if (sharedBuf != null) {
                sharedBuf.release();
            }
        }
        evictSlowClients(slowClients, userQueueDest);
        return delivered;
    }

    public int revokeChannelSubscription(long channelId, long userId) {
        revocationVersion.incrementAndGet();
        return revokeTopicPrefixForUser("/topic/channels/" + channelId, userId);
    }

    public void revokeAllForChannel(long channelId) {
        revocationVersion.incrementAndGet();
        revokeTopicPrefixForAll("/topic/channels/" + channelId);
    }

    public int revokeConversationSubscription(long conversationId, long userId) {
        revocationVersion.incrementAndGet();
        return revokeTopicPrefixForUser("/topic/conversations/" + conversationId, userId);
    }

    public int closeAllForUser(long userId, @Nullable CloseReason reason) {
        revocationVersion.incrementAndGet();
        Set<WsClient> userClients = clientsByUserId.get(userId);
        if (userClients == null || userClients.isEmpty()) {
            return 0;
        }
        CloseReason closeReason = reason != null ? reason : SUSPENDED_CLOSE;
        int closed = 0;
        for (WsClient client : List.copyOf(userClients)) {
            unregister(client);
            client.closeAndForceDrop(closeReason);
            closed++;
        }
        return closed;
    }

    public int liveSessionCount() {
        return clientsBySessionId.size();
    }

    public int subscriberCount(String internalDest) {
        Set<WsClient> subs = subscribersByDest.get(internalDest);
        return subs == null ? 0 : subs.size();
    }

    public Set<Long> onlineUserIds() {
        return Set.copyOf(clientsByUserId.keySet());
    }

    public long droppedSlowConsumerFrames() {
        return droppedSlowConsumerFrames.sum();
    }

    public long slowConsumerEvictions() {
        return slowConsumerEvictions.sum();
    }

    public static String userQueueInternalKey(long userId, String userQueueDest) {
        return "user:" + userId + ":" + userQueueDest;
    }

    /**
     * Evicts a slow or overloaded client with {@link #SLOW_CONSUMER_CLOSE} (1013) plus a forced
     * Netty channel close timer so clients reconnect, resubscribe, and backfill while stalled
     * peers cannot pin write buffers indefinitely.
     */
    public void evictSlowConsumer(WsClient client) {
        droppedSlowConsumerFrames.increment();
        slowConsumerEvictions.increment();
        log.debug("Evicting slow WebSocket consumer session={} user={}", client.sessionId(), client.username());
        unregister(client);
        client.closeAndForceDrop(SLOW_CONSUMER_CLOSE);
    }

    /**
     * True inbound read-idle sweeper: disconnects half-open peers that have sent zero frames
     * (including {@code ping}) for 75 seconds, even in busy rooms where outbound broadcasts keep
     * completing into the kernel send buffer and resetting Netty's all-idle timer.
     */
    @Scheduled(fixedDelay = "25s")
    void sweepReadIdleClients() {
        sweepReadIdleClients(System.nanoTime());
    }

    int sweepReadIdleClients(long nowNano) {
        int evicted = 0;
        for (WsClient client : clientsBySessionId.values()) {
            if (nowNano - client.lastInboundNano() > READ_IDLE_TIMEOUT_NANOS) {
                unregister(client);
                client.closeAndForceDrop(IDLE_TIMEOUT_CLOSE);
                evicted++;
            }
        }
        return evicted;
    }

    private int revokeTopicPrefixForUser(String baseTopic, long userId) {
        Set<WsClient> userClients = clientsByUserId.get(userId);
        if (userClients == null || userClients.isEmpty()) {
            return 0;
        }
        int revoked = 0;
        for (WsClient client : List.copyOf(userClients)) {
            synchronized (client) {
                List<String> removed = client.untrackByPrefix(baseTopic);
                for (String dest : removed) {
                    removeSubscriber(dest, client);
                    revoked++;
                }
            }
        }
        return revoked;
    }

    private void revokeTopicPrefixForAll(String baseTopic) {
        String subPrefix = baseTopic + "/";
        for (String dest : List.copyOf(subscribersByDest.keySet())) {
            if (!dest.equals(baseTopic) && !dest.startsWith(subPrefix)) {
                continue;
            }
            Set<WsClient> removedSubs = subscribersByDest.remove(dest);
            if (removedSubs == null) {
                continue;
            }
            for (WsClient client : List.copyOf(removedSubs)) {
                synchronized (client) {
                    client.untrack(null, dest);
                }
            }
        }
    }

    private void removeSubscriber(String internalDest, WsClient client) {
        subscribersByDest.computeIfPresent(internalDest, (d, set) -> {
            set.remove(client);
            return set.isEmpty() ? null : set;
        });
    }

    private int fanOut(Set<WsClient> subs, String wireDest, String bodyJson) {
        boolean ephemeral = isEphemeralDestination(wireDest);
        String wireFrame = buildEventWireFrame(wireDest, bodyJson);
        ByteBuf sharedBuf = encodeDirectWireFrame(wireFrame);
        int delivered = 0;
        List<WsClient> slowClients = null;
        try {
            for (WsClient client : subs) {
                var result = client.writeSharedFrame(sharedBuf, wireFrame);
                if (result == WsClient.WriteResult.WRITTEN) {
                    delivered++;
                } else if (result == WsClient.WriteResult.UNWRITABLE) {
                    droppedSlowConsumerFrames.increment();
                    if (!ephemeral) {
                        if (slowClients == null) {
                            slowClients = new ArrayList<>(2);
                        }
                        slowClients.add(client);
                    }
                }
            }
        } finally {
            sharedBuf.release();
        }
        evictSlowClients(slowClients, wireDest);
        return delivered;
    }

    private void evictSlowClients(@Nullable List<WsClient> slowClients, String wireDest) {
        if (slowClients == null) return;
        for (WsClient slow : slowClients) {
            slowConsumerEvictions.increment();
            log.debug("Evicting slow WebSocket consumer session={} user={} dest={}",
                    slow.sessionId(), slow.username(), wireDest);
            unregister(slow);
            slow.closeAndForceDrop(SLOW_CONSUMER_CLOSE);
        }
    }

    private static ByteBuf encodeDirectWireFrame(String wireFrame) {
        ByteBuf buf = ByteBufAllocator.DEFAULT.directBuffer(ByteBufUtil.utf8MaxBytes(wireFrame));
        try {
            ByteBufUtil.writeUtf8(buf, wireFrame);
            return buf;
        } catch (Throwable t) {
            buf.release();
            throw t;
        }
    }

    static boolean isEphemeralDestination(String wireDest) {
        return wireDest != null
                && (wireDest.endsWith("/typing") || "/topic/presence".equals(wireDest));
    }

    private String serializePayload(Object payload) {
        if (payload == null) {
            return "null";
        }
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (IOException e) {
            log.error("Failed to serialize WebSocket payload of type {}", payload.getClass().getName(), e);
            throw new IllegalStateException("Failed to serialize WebSocket payload", e);
        }
    }

    static String buildEventWireFrame(String dest, String rawBodyJson) {
        StringBuilder sb = new StringBuilder(dest.length() + rawBodyJson.length() + 36);
        sb.append("{\"op\":\"event\",\"dest\":\"");
        appendJsonEscaped(sb, dest);
        sb.append("\",\"body\":");
        sb.append(rawBodyJson);
        sb.append('}');
        return sb.toString();
    }

    static String buildErrorFrame(@Nullable String code, @Nullable String message) {
        String safeCode = code != null ? code : "error";
        String safeMessage = message != null ? message : safeCode;
        StringBuilder sb = new StringBuilder(safeCode.length() + safeMessage.length() + 40);
        sb.append("{\"op\":\"err\",\"code\":\"");
        appendJsonEscaped(sb, safeCode);
        sb.append("\",\"message\":\"");
        appendJsonEscaped(sb, safeMessage);
        sb.append("\"}");
        return sb.toString();
    }

    static String buildAckFrame(String id) {
        StringBuilder sb = new StringBuilder(id.length() + 24);
        sb.append("{\"op\":\"ack\",\"id\":\"");
        appendJsonEscaped(sb, id);
        sb.append("\"}");
        return sb.toString();
    }

    static void appendJsonEscaped(StringBuilder sb, String s) {
        if (s == null) return;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
    }
}
