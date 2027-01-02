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
 * High-throughput, O(1), tenant-isolated Netty WebSocket session and subscription hub replacing
 * Spring's STOMP simple broker, {@code DefaultSubscriptionRegistry}, {@code SimpUserRegistry},
 * {@code SuspendedSessionEvictor}, and STOMP subscription revokers in a single compact registry.
 *
 * <p>Tenant isolation invariants:
 * <ul>
 *   <li>Every {@link WsClient} is pinned to a single {@code tenantId} and tenant-scoped
 *       {@code userId}. There is NO global username index.</li>
 *   <li>Tenant-wide open topics ({@code /topic/presence}, {@code /topic/users}) are internally
 *       partitioned under {@code tenant:{tenantId}:{dest}} and can ONLY be published via
 *       {@link #broadcastToTenant(long, String, Object)} — calling unscoped {@link #broadcast} on
 *       them fails fast.</li>
 *   <li>All user-queue deliveries route strictly by tenant-scoped {@code userId} via
 *       {@link #sendToUser}, {@link #sendToUserIds}, and {@link #sendRawJsonToUserIds}, preserving
 *       zero-copy pooled direct {@link ByteBuf} fan-out.</li>
 * </ul>
 *
 * <p>Back-pressure semantics: when a client exceeds Netty's 512 KiB write-buffer watermark on any
 * durable destination (anything other than ephemeral {@code /typing} or {@code /topic/presence}),
 * the server unregisters and closes the socket with {@link #SLOW_CONSUMER_CLOSE} (1013) so the
 * client detects disconnect, reconnects, and runs its missed-message backfill rather than silently
 * losing messages.
 */
@Singleton
public class WsHub {

    private static final Logger log = LoggerFactory.getLogger(WsHub.class);
    public static final CloseReason SUSPENDED_CLOSE = new CloseReason(1008, "Account suspended");
    public static final CloseReason TOKEN_EXPIRED_CLOSE = new CloseReason(1008, "token_expired");
    public static final CloseReason IDENTITY_RELINKED_CLOSE = new CloseReason(1008, "identity_relinked");
    public static final CloseReason SLOW_CONSUMER_CLOSE = new CloseReason(1013, "Slow consumer");
    public static final CloseReason IDLE_TIMEOUT_CLOSE = new CloseReason(1001, "Idle timeout");
    static final long READ_IDLE_TIMEOUT_NANOS = Duration.ofSeconds(75).toNanos();
    static final long REVALIDATION_LEAD_MS = 30_000L;
    static final long REVALIDATION_GRACE_MS = 30_000L;

    public static final Set<String> TENANT_SCOPED_OPEN_TOPICS = Set.of(
            "/topic/presence",
            "/topic/users");

    private final JsonMapper jsonMapper;
    private final @Nullable PresenceTracker presenceTracker;
    private volatile @Nullable Consumer<WsClient> offlineListener;
    private volatile @Nullable Consumer<WsClient> sessionClosedListener;
    private volatile @Nullable Consumer<WsClient> sessionRevalidator;

    private final ConcurrentHashMap<String, WsClient> clientsBySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<WsClient>> clientsByUserId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<WsClient>> clientsByTenant = new ConcurrentHashMap<>();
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

    /**
     * Registers an asynchronous callback that revalidates a browser OIDC WebSocket's HTTP session
     * and Keycloak organization membership in place so active calls and healthy tabs extend their
     * lease without dropping, while revoked/logged-out sessions are disconnected promptly.
     */
    public void setSessionRevalidator(@Nullable Consumer<WsClient> revalidator) {
        this.sessionRevalidator = revalidator;
    }

    /** Returns {@code true} if {@code client} supports in-place browser session revalidation. */
    public boolean canRevalidateInPlace(WsClient client) {
        return sessionRevalidator != null && client.httpSessionId() != null;
    }

    /**
     * Returns {@code true} once {@code client} is past its hard expiration deadline (exact
     * {@link WsClient#expiresAtEpochMs()} for Bearer JWTs/API keys, or plus
     * {@link #REVALIDATION_GRACE_MS} for browser OIDC sockets supporting in-place revalidation).
     */
    public boolean isPastHardExpiry(WsClient client, long nowEpochMs) {
        long deadline = client.expiresAtEpochMs();
        if (deadline <= WsClient.NO_EXPIRY) {
            return false;
        }
        long hardDeadline = canRevalidateInPlace(client) ? deadline + REVALIDATION_GRACE_MS : deadline;
        return nowEpochMs >= hardDeadline;
    }

    /** Triggers asynchronous in-place revalidation when {@code client} is approaching its lease deadline. */
    public void triggerRevalidationIfDue(WsClient client, long nowEpochMs) {
        var revalidator = sessionRevalidator;
        if (revalidator == null || !client.isRevalidationDue(nowEpochMs, REVALIDATION_LEAD_MS)) {
            return;
        }
        if (client.tryStartRevalidation()) {
            try {
                revalidator.accept(client);
            } catch (Throwable t) {
                client.finishRevalidation();
                log.debug("Failed to schedule WS session revalidation for session {}: {}",
                        client.sessionId(), t.getMessage());
            }
        }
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
            clientsByTenant.compute(client.tenantId(), (tid, set) -> {
                if (set == null) {
                    set = ConcurrentHashMap.newKeySet(4);
                }
                set.add(client);
                return set;
            });
            if (client.userId() >= 0) {
                clientsByUserId.compute(client.userId(), (uid, set) -> {
                    if (set == null) {
                        set = ConcurrentHashMap.newKeySet(2);
                    }
                    set.add(client);
                    return set;
                });
            }
            return presenceTracker != null
                    && presenceTracker.connect(
                            client.tenantId(), client.userId(), client.username(),
                            client.sessionId(), client.lastInputAt());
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
            clientsByTenant.computeIfPresent(client.tenantId(), (tid, set) -> {
                set.remove(client);
                return set.isEmpty() ? null : set;
            });
            if (client.userId() >= 0) {
                clientsByUserId.computeIfPresent(client.userId(), (uid, set) -> {
                    set.remove(client);
                    return set.isEmpty() ? null : set;
                });
            }
            Set<String> drained = client.markClosedAndDrainDestinations();
            for (String dest : drained) {
                removeSubscriber(dest, client);
            }
            String offlineName = presenceTracker == null ? null
                    : presenceTracker.disconnectReturningUsername(
                            client.tenantId(), client.userId(), client.username(), client.sessionId());
            wentOffline = offlineName != null;
            if (wentOffline) {
                client.setOfflineUsername(offlineName);
            }
        }
        // Invoke session-closed and offline listeners strictly OUTSIDE `synchronized (client)`:
        // listeners perform DB reads, call cleanup, or presence fan-out and could deadlock or stall
        // concurrent hub operations if executed while holding the per-client monitor.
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
     * Subscribes {@code client} to {@code dest} under {@code subId}, enforcing the per-session
     * active subscription cap, automatically partitioning tenant-wide open topics by
     * {@code client.tenantId()}, and synchronizing against concurrent close/untrack so hub state
     * and per-client state can never diverge.
     */
    public WsClient.TrackStatus subscribe(WsClient client, String subId, String dest) {
        String internalDest = resolveInternalDest(client, dest);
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

    public void unsubscribe(WsClient client, @Nullable String subId, @Nullable String dest) {
        String internalDest = dest == null ? null : resolveInternalDest(client, dest);
        synchronized (client) {
            List<String> dropped = client.untrack(subId, internalDest);
            for (String d : dropped) {
                removeSubscriber(d, client);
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

    /**
     * Broadcasts a payload to a room-scoped topic ({@code /topic/channels/{id}} or
     * {@code /topic/conversations/{id}}). Refuses tenant-wide open topics ({@code /topic/presence},
     * {@code /topic/users}), which MUST use {@link #broadcastToTenant(long, String, Object)}.
     */
    public int broadcast(String dest, Object payload) {
        rejectGlobalBroadcastOnTenantTopic(dest);
        Set<WsClient> subs = subscribersByDest.get(dest);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, dest, serializePayload(payload), -1L);
    }

    public int broadcastRawJson(String dest, String rawBodyJson) {
        rejectGlobalBroadcastOnTenantTopic(dest);
        Set<WsClient> subs = subscribersByDest.get(dest);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, dest, rawBodyJson, -1L);
    }

    /**
     * Broadcasts a payload exclusively to subscribers in {@code tenantId}, keeping the wire
     * destination unchanged (e.g. {@code /topic/presence} or {@code /topic/users}) while
     * isolating delivery strictly to that tenant using ONE shared pooled direct {@link ByteBuf}.
     */
    public int broadcastToTenant(long tenantId, String dest, Object payload) {
        Set<WsClient> subs = subscribersByDest.get(lookupKeyForTenant(tenantId, dest));
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, dest, serializePayload(payload), tenantId);
    }

    public int broadcastRawJsonToTenant(long tenantId, String dest, String rawBodyJson) {
        Set<WsClient> subs = subscribersByDest.get(lookupKeyForTenant(tenantId, dest));
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, dest, rawBodyJson, tenantId);
    }

    private static String lookupKeyForTenant(long tenantId, String wireDest) {
        return isTenantScopedOpenTopic(wireDest) ? tenantTopicInternalKey(tenantId, wireDest) : wireDest;
    }

    public int sendToUser(long userId, String userQueueDest, Object payload) {
        String internalKey = userQueueInternalKey(userId, userQueueDest);
        Set<WsClient> subs = subscribersByDest.get(internalKey);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, userQueueDest, serializePayload(payload), -1L);
    }

    public int sendRawJsonToUser(long userId, String userQueueDest, String rawBodyJson) {
        String internalKey = userQueueInternalKey(userId, userQueueDest);
        Set<WsClient> subs = subscribersByDest.get(internalKey);
        if (subs == null || subs.isEmpty()) {
            return 0;
        }
        return fanOut(subs, userQueueDest, rawBodyJson, -1L);
    }

    /**
     * Fans out a single payload to multiple tenant-scoped {@code userId}s using ONE shared pooled
     * direct {@link ByteBuf} (zero serialization and zero allocation if no recipient is subscribed).
     */
    public int sendToUserIds(Collection<Long> userIds, String userQueueDest, Object payload) {
        if (userIds == null || userIds.isEmpty()) return 0;
        boolean anySubscribed = false;
        for (Long userId : userIds) {
            if (userId == null) continue;
            Set<WsClient> subs = subscribersByDest.get(userQueueInternalKey(userId, userQueueDest));
            if (subs != null && !subs.isEmpty()) {
                anySubscribed = true;
                break;
            }
        }
        if (!anySubscribed) return 0;
        return sendRawJsonToUserIds(userIds, userQueueDest, serializePayload(payload));
    }

    /**
     * Fans out a single pre-serialized user-queue payload to multiple tenant-scoped {@code userId}s
     * using ONE shared pooled direct {@link ByteBuf} (zero-copy {@code retainedDuplicate()} across
     * every online recipient's socket, and zero allocation if no recipient is subscribed).
     */
    public int sendRawJsonToUserIds(Collection<Long> userIds, String userQueueDest, String rawBodyJson) {
        if (userIds == null || userIds.isEmpty()) return 0;
        boolean ephemeral = isEphemeralDestination(userQueueDest);
        String wireFrame = null;
        ByteBuf sharedBuf = null;
        int delivered = 0;
        List<WsClient> slowClients = null;
        try {
            for (Long userId : userIds) {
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

    /** Closes all live WebSocket sessions for a tenant-scoped {@code userId} (e.g. ban or org revocation). */
    public void disconnectUser(long userId) {
        closeAllForUser(userId, SUSPENDED_CLOSE);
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

    public int liveSessionCount(long tenantId) {
        Set<WsClient> set = clientsByTenant.get(tenantId);
        return set == null ? 0 : set.size();
    }

    public int subscriberCount(String internalDest) {
        Set<WsClient> subs = subscribersByDest.get(internalDest);
        return subs == null ? 0 : subs.size();
    }

    public int subscriberCount(long tenantId, String wireDest) {
        String key = isTenantScopedOpenTopic(wireDest)
                ? tenantTopicInternalKey(tenantId, wireDest)
                : wireDest;
        return subscriberCount(key);
    }

    public Set<Long> onlineUserIds() {
        return Set.copyOf(clientsByUserId.keySet());
    }

    public Set<Long> onlineUserIds(long tenantId) {
        Set<WsClient> set = clientsByTenant.get(tenantId);
        if (set == null || set.isEmpty()) return Set.of();
        var ids = new java.util.HashSet<Long>(set.size());
        for (WsClient c : set) {
            if (c.userId() >= 0) ids.add(c.userId());
        }
        return Set.copyOf(ids);
    }

    public long droppedSlowConsumerFrames() {
        return droppedSlowConsumerFrames.sum();
    }

    public long slowConsumerEvictions() {
        return slowConsumerEvictions.sum();
    }

    public static boolean isTenantScopedOpenTopic(@Nullable String dest) {
        return dest != null && TENANT_SCOPED_OPEN_TOPICS.contains(dest);
    }

    public static String tenantTopicInternalKey(long tenantId, String topicDest) {
        return "tenant:" + tenantId + ":" + topicDest;
    }

    public static String userQueueInternalKey(long userId, String userQueueDest) {
        return "user:" + userId + ":" + userQueueDest;
    }

    public static String resolveInternalDest(WsClient client, String dest) {
        if (dest.startsWith("/user/queue/")) {
            return userQueueInternalKey(client.userId(), dest);
        }
        if (isTenantScopedOpenTopic(dest)) {
            return tenantTopicInternalKey(client.tenantId(), dest);
        }
        return dest;
    }

    private static void rejectGlobalBroadcastOnTenantTopic(@Nullable String dest) {
        if (isTenantScopedOpenTopic(dest)) {
            throw new IllegalArgumentException(
                    "Tenant-wide topic '" + dest + "' must be published via broadcastToTenant(tenantId, dest, payload)");
        }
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
     * Periodic liveness &amp; token-expiry sweeper:
     * <ul>
     *   <li>Proactively revalidates browser OIDC sockets in place ({@link #REVALIDATION_LEAD_MS}
     *       ahead of deadline) so active WebRTC calls and healthy tabs extend their lease without
     *       disconnecting or flashing offline, while logged-out / org-removed sessions are closed
     *       immediately with {@link #TOKEN_EXPIRED_CLOSE}.</li>
     *   <li>Hard-closes non-revalidatable sockets (Bearer JWTs at {@code exp}, API keys at
     *       {@code expiresAt}) immediately once expired, and hard-closes browser sockets that
     *       exceed {@link #REVALIDATION_GRACE_MS} without extending their lease.</li>
     *   <li>Disconnects half-open peers that have sent zero inbound frames (including {@code ping})
     *       for 75 seconds with {@link #IDLE_TIMEOUT_CLOSE}, even in busy rooms where outbound
     *       broadcasts keep resetting Netty's all-idle timer.</li>
     * </ul>
     */
    @Scheduled(fixedDelay = "25s")
    void sweepReadIdleClients() {
        sweepReadIdleClients(System.nanoTime(), System.currentTimeMillis());
    }

    int sweepReadIdleClients(long nowNano) {
        return sweepReadIdleClients(nowNano, System.currentTimeMillis());
    }

    int sweepReadIdleClients(long nowNano, long nowEpochMs) {
        int evicted = 0;
        for (WsClient client : clientsBySessionId.values()) {
            if (canRevalidateInPlace(client)) {
                triggerRevalidationIfDue(client, nowEpochMs);
            }
            if (isPastHardExpiry(client, nowEpochMs)) {
                unregister(client);
                client.closeAndForceDrop(TOKEN_EXPIRED_CLOSE);
                evicted++;
            } else if (nowNano - client.lastInboundNano() > READ_IDLE_TIMEOUT_NANOS) {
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

    private int fanOut(Set<WsClient> subs, String wireDest, String bodyJson, long requiredTenantId) {
        boolean ephemeral = isEphemeralDestination(wireDest);
        String wireFrame = buildEventWireFrame(wireDest, bodyJson);
        ByteBuf sharedBuf = null;
        int delivered = 0;
        List<WsClient> slowClients = null;
        try {
            for (WsClient client : subs) {
                if (requiredTenantId >= 0 && client.tenantId() != requiredTenantId) {
                    continue;
                }
                if (sharedBuf == null) {
                    sharedBuf = encodeDirectWireFrame(wireFrame);
                }
                var result = client.writeSharedFrame(sharedBuf, wireFrame);
                if (result == WsClient.WriteResult.WRITTEN) {
                    delivered++;
                } else if (result == WsClient.WriteResult.UNWRITABLE) {
                    droppedSlowConsumerFrames.increment();
                    // Ephemeral topics (/typing, /topic/presence) drop frames silently under pressure;
                    // durable rooms/queues evict with 1013 so the client reconnects and backfills.
                    if (!ephemeral) {
                        if (slowClients == null) {
                            slowClients = new ArrayList<>(2);
                        }
                        slowClients.add(client);
                    }
                }
            }
        } finally {
            if (sharedBuf != null) {
                sharedBuf.release();
            }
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
