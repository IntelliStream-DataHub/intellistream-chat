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

import ai.intellistream.chat.domain.User;
import io.micronaut.websocket.CloseReason;
import io.micronaut.websocket.WebSocketSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Compact per-connection state held by {@link WsHub}. Pins an immutable {@code tenantId},
 * {@code tenantSlug}, tenant-scoped {@link User}, and credential {@code expiresAtEpochMs}
 * (enforced on every inbound frame and by {@link WsHub#sweepReadIdleClients}).
 *
 * <p><b>Concurrency &amp; memory invariants:</b>
 * <ul>
 *   <li><b>Strict lock ordering:</b> {@code synchronized (this)} -&gt; {@code synchronized (serialLock)}
 *       (used in {@link #markClosedAndDrainDestinations}). Code holding {@code serialLock} MUST NEVER
 *       acquire {@code this} (or call back into {@link WsHub}) to guarantee deadlock freedom.</li>
 *   <li><b>Independent serial queue caps:</b> {@link #pendingSubCount} (max {@link #MAX_PENDING_SUB_TASKS})
 *       and {@link #pendingSendCount} (max {@link #MAX_PENDING_SEND_TASKS}) are tracked separately on
 *       one FIFO queue so a burst of {@code sub} frames cannot starve {@code send} or let an
 *       {@code unsub} overtake an in-flight {@code sub}.</li>
 *   <li><b>Netty {@link ByteBuf} ownership:</b> {@link #writeSharedFrame} retains one duplicate per
 *       recipient before handing it to {@code writeAndFlush} (caller releases the master buffer);
 *       {@link #sendText} allocates a direct buffer and transfers ownership to {@code writeAndFlush}
 *       (releasing in {@code finally} only if allocation/encoding fails before handoff).</li>
 * </ul>
 */
public final class WsClient {

    public static final long NO_EXPIRY = 0L;
    public static final int MAX_ACTIVE_SUBSCRIPTIONS = 512;
    public static final int SUBSCRIBE_LIMIT_PER_MIN = 2000;
    public static final int MAX_PENDING_SEND_TASKS = 64;
    public static final int MAX_PENDING_SUB_TASKS = MAX_ACTIVE_SUBSCRIPTIONS;
    private static final long SUBSCRIBE_WINDOW_NANOS = Duration.ofMinutes(1).toNanos();

    private final String sessionId;
    private final WebSocketSession session;
    private final @Nullable Channel nettyChannel;
    private final long tenantId;
    private final String tenantSlug;
    private final User user;
    private final long userId;
    private final String username;
    private final Instant connectedAt;
    private final @Nullable String httpSessionId;
    private volatile long expiresAtEpochMs;
    private final AtomicBoolean revalidating = new AtomicBoolean(false);
    private volatile Instant lastInputAt;
    private volatile long lastInboundNano = System.nanoTime();
    private volatile @Nullable String offlineUsername;

    // Inline sliding-window subscribe budget (guarded by `this`)
    private long subWindowStart = System.nanoTime();
    private int subPrevCount;
    private int subCurrCount;

    // Active subscriptions (guarded by `this`, allocated lazily with compact capacity)
    private boolean closed;
    private @Nullable Map<String, String> internalDestBySubId;
    private @Nullable Map<String, Integer> refCountByInternalDest;

    // Bounded FIFO serial execution queue (guarded by `serialLock`, allocated lazily)
    private record QueuedTask(Runnable runnable, boolean isSend) {}

    private final Object serialLock = new Object();
    private @Nullable ArrayDeque<QueuedTask> pendingSerial;
    private int pendingSendCount;
    private int pendingSubCount;
    private boolean drainingSerial;
    private boolean serialClosed;

    public WsClient(WebSocketSession session,
                    @Nullable Channel nettyChannel,
                    long tenantId,
                    @Nullable String tenantSlug,
                    User user,
                    Instant lastInputAt) {
        this(session, nettyChannel, tenantId, tenantSlug, user, lastInputAt, NO_EXPIRY);
    }

    public WsClient(WebSocketSession session,
                    @Nullable Channel nettyChannel,
                    long tenantId,
                    @Nullable String tenantSlug,
                    User user,
                    Instant lastInputAt,
                    long expiresAtEpochMs) {
        this(session, nettyChannel, tenantId, tenantSlug, user, lastInputAt, expiresAtEpochMs, null);
    }

    public WsClient(WebSocketSession session,
                    @Nullable Channel nettyChannel,
                    long tenantId,
                    @Nullable String tenantSlug,
                    User user,
                    Instant lastInputAt,
                    long expiresAtEpochMs,
                    @Nullable String httpSessionId) {
        this.sessionId = session.getId();
        this.session = session;
        this.nettyChannel = nettyChannel;
        this.tenantId = tenantId;
        this.tenantSlug = tenantSlug != null ? tenantSlug : "";
        this.user = user;
        this.userId = user.id() != null ? user.id() : -1L;
        this.username = user.username();
        this.connectedAt = Instant.now();
        this.httpSessionId = (httpSessionId != null && !httpSessionId.isBlank()) ? httpSessionId : null;
        this.lastInputAt = lastInputAt != null ? lastInputAt : this.connectedAt;
        this.expiresAtEpochMs = expiresAtEpochMs > 0L ? expiresAtEpochMs : NO_EXPIRY;
    }

    public WsClient(WebSocketSession session,
                    @Nullable Channel nettyChannel,
                    User user,
                    Instant lastInputAt) {
        this(session,
                nettyChannel,
                Objects.requireNonNull(user.tenantId(), "user.tenantId"),
                "",
                user,
                lastInputAt,
                NO_EXPIRY);
    }

    public String sessionId() {
        return sessionId;
    }

    public WebSocketSession session() {
        return session;
    }

    public @Nullable Channel nettyChannel() {
        return nettyChannel;
    }

    public long tenantId() {
        return tenantId;
    }

    public String tenantSlug() {
        return tenantSlug;
    }

    public User user() {
        return user;
    }

    public long userId() {
        return userId;
    }

    public String username() {
        return username;
    }

    /** Canonical username that went offline (may differ from {@link #username()} if renamed while online). */
    public String offlineUsername() {
        String resolved = offlineUsername;
        return resolved != null ? resolved : username;
    }

    void setOfflineUsername(@Nullable String offlineUsername) {
        this.offlineUsername = offlineUsername;
    }

    public Instant connectedAt() {
        return connectedAt;
    }

    /** Epoch-millis deadline after which this socket must be closed ({@link #NO_EXPIRY} if unbounded). */
    public long expiresAtEpochMs() {
        return expiresAtEpochMs;
    }

    /**
     * Associated browser HTTP session id for in-place OIDC lease revalidation, or {@code null} for
     * stateless Bearer JWT / API-key sockets that hard-expire at {@link #expiresAtEpochMs()}.
     */
    public @Nullable String httpSessionId() {
        return httpSessionId;
    }

    /** Extends the lease deadline in place after successful server-side OIDC session revalidation. */
    public void extendExpiry(long nextExpiresAtEpochMs) {
        if (nextExpiresAtEpochMs > NO_EXPIRY) {
            this.expiresAtEpochMs = nextExpiresAtEpochMs;
        }
    }

    /** True once this socket's underlying JWT, API key, or bounded browser WS window has elapsed. */
    public boolean isExpired(long nowEpochMs) {
        long deadline = expiresAtEpochMs;
        return deadline > NO_EXPIRY && nowEpochMs >= deadline;
    }

    /** True when an in-place OIDC session revalidation should run ahead of {@link #expiresAtEpochMs()}. */
    public boolean isRevalidationDue(long nowEpochMs, long leadMs) {
        long deadline = expiresAtEpochMs;
        return httpSessionId != null && deadline > NO_EXPIRY && nowEpochMs >= (deadline - leadMs);
    }

    public boolean tryStartRevalidation() {
        return revalidating.compareAndSet(false, true);
    }

    public void finishRevalidation() {
        revalidating.set(false);
    }

    public Instant lastInputAt() {
        return lastInputAt;
    }

    public void updateLastInputAt(Instant at) {
        if (at != null) {
            this.lastInputAt = at;
        }
    }

    public void touchInbound() {
        this.lastInboundNano = System.nanoTime();
    }

    public long lastInboundNano() {
        return lastInboundNano;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized int activeSubscriptionCount() {
        return internalDestBySubId == null ? 0 : internalDestBySubId.size();
    }

    public synchronized Set<String> subscribedInternalDestinations() {
        return refCountByInternalDest == null || refCountByInternalDest.isEmpty()
                ? Set.of()
                : Set.copyOf(refCountByInternalDest.keySet());
    }

    /**
     * Enqueues a blocking task onto this client's bounded FIFO serial queue and drains it on
     * {@code executor} (virtual threads). Returns {@code false} if closed or queue is full.
     */
    public boolean enqueueSerial(ExecutorService executor, Runnable task) {
        return enqueueSerial(executor, task, MAX_PENDING_SUB_TASKS, false);
    }

    public boolean enqueueSerialSend(ExecutorService executor, Runnable task) {
        return enqueueSerial(executor, task, MAX_PENDING_SEND_TASKS, true);
    }

    public boolean enqueueSerialSub(ExecutorService executor, Runnable task) {
        return enqueueSerial(executor, task, MAX_PENDING_SUB_TASKS, false);
    }

    private boolean enqueueSerial(ExecutorService executor, Runnable task, int maxPending, boolean isSend) {
        boolean startDrain = false;
        synchronized (serialLock) {
            if (serialClosed) {
                return false;
            }
            if (pendingSerial == null) {
                pendingSerial = new ArrayDeque<>(4);
            }
            int currentBucket = isSend ? pendingSendCount : pendingSubCount;
            if (currentBucket >= maxPending) {
                return false;
            }
            pendingSerial.addLast(new QueuedTask(task, isSend));
            if (isSend) {
                pendingSendCount++;
            } else {
                pendingSubCount++;
            }
            if (!drainingSerial) {
                drainingSerial = true;
                startDrain = true;
            }
        }
        if (startDrain) {
            try {
                executor.execute(this::drainSerialLoop);
            } catch (Throwable rejected) {
                synchronized (serialLock) {
                    drainingSerial = false;
                    pendingSendCount = 0;
                    pendingSubCount = 0;
                    if (pendingSerial != null) {
                        pendingSerial.clear();
                    }
                }
                throw rejected;
            }
        }
        return true;
    }

    /**
     * Runs a fast in-memory task (such as {@code unsub} or open-topic {@code sub}) inline if no
     * earlier blocking tasks are draining/queued, or enqueues it at the tail of the serial queue
     * so it can never overtake an earlier in-flight {@code sub} or {@code send}.
     */
    public boolean runInlineOrEnqueueSerial(ExecutorService executor, Runnable task) {
        return runInlineOrEnqueueSerial(executor, task, MAX_PENDING_SUB_TASKS);
    }

    public boolean runInlineOrEnqueueSerial(ExecutorService executor, Runnable task, int maxPending) {
        synchronized (serialLock) {
            if (serialClosed) {
                return false;
            }
            if (!drainingSerial && (pendingSerial == null || pendingSerial.isEmpty())) {
                drainingSerial = true;
            } else {
                if (pendingSerial == null) {
                    pendingSerial = new ArrayDeque<>(4);
                }
                if (pendingSubCount >= maxPending) {
                    return false;
                }
                pendingSerial.addLast(new QueuedTask(task, false));
                pendingSubCount++;
                return true;
            }
        }
        try {
            task.run();
        } finally {
            boolean moreQueued;
            synchronized (serialLock) {
                moreQueued = !serialClosed && pendingSerial != null && !pendingSerial.isEmpty();
                if (!moreQueued) {
                    drainingSerial = false;
                }
            }
            if (moreQueued) {
                try {
                    executor.execute(this::drainSerialLoop);
                } catch (Throwable rejected) {
                    synchronized (serialLock) {
                        drainingSerial = false;
                        pendingSendCount = 0;
                        pendingSubCount = 0;
                        if (pendingSerial != null) {
                            pendingSerial.clear();
                        }
                    }
                    throw rejected;
                }
            }
        }
        return true;
    }

    private void drainSerialLoop() {
        while (true) {
            QueuedTask next;
            synchronized (serialLock) {
                if (serialClosed || pendingSerial == null || pendingSerial.isEmpty()) {
                    drainingSerial = false;
                    return;
                }
                next = pendingSerial.pollFirst();
                if (next.isSend()) {
                    pendingSendCount = Math.max(0, pendingSendCount - 1);
                } else {
                    pendingSubCount = Math.max(0, pendingSubCount - 1);
                }
            }
            try {
                next.runnable().run();
            } catch (Throwable ignored) {
                // Individual tasks handle and report their own errors to the client.
            }
        }
    }

    synchronized boolean tryAcquireSubscribeBudget() {
        long now = System.nanoTime();
        long elapsed = now - subWindowStart;
        if (elapsed >= SUBSCRIBE_WINDOW_NANOS * 2) {
            subWindowStart = now;
            subPrevCount = 0;
            subCurrCount = 0;
            elapsed = 0;
        } else if (elapsed >= SUBSCRIBE_WINDOW_NANOS) {
            subWindowStart += SUBSCRIBE_WINDOW_NANOS;
            subPrevCount = subCurrCount;
            subCurrCount = 0;
            elapsed = now - subWindowStart;
        }
        double weight = (double) (SUBSCRIBE_WINDOW_NANOS - elapsed) / (double) SUBSCRIBE_WINDOW_NANOS;
        if (subCurrCount + subPrevCount * weight >= SUBSCRIBE_LIMIT_PER_MIN) {
            return false;
        }
        subCurrCount++;
        return true;
    }

    synchronized TrackResult trackSubscription(String subId, String internalDest) {
        if (closed) {
            return TrackResult.CLOSED;
        }
        if (internalDestBySubId == null) {
            internalDestBySubId = new HashMap<>(4);
            refCountByInternalDest = new HashMap<>(4);
        }
        String previous = internalDestBySubId.get(subId);
        if (internalDest.equals(previous)) {
            return TrackResult.ALREADY_SUBSCRIBED;
        }
        if (previous == null && internalDestBySubId.size() >= MAX_ACTIVE_SUBSCRIPTIONS) {
            return TrackResult.CAP_EXCEEDED;
        }
        String removedOldDest = null;
        if (previous != null) {
            int rem = refCountByInternalDest.getOrDefault(previous, 1) - 1;
            if (rem <= 0) {
                refCountByInternalDest.remove(previous);
                removedOldDest = previous;
            } else {
                refCountByInternalDest.put(previous, rem);
            }
        }
        internalDestBySubId.put(subId, internalDest);
        int nextCount = refCountByInternalDest.getOrDefault(internalDest, 0) + 1;
        refCountByInternalDest.put(internalDest, nextCount);
        return new TrackResult(TrackStatus.OK, nextCount == 1, removedOldDest);
    }

    synchronized List<String> untrack(@Nullable String subId, @Nullable String internalDest) {
        if (internalDestBySubId == null || refCountByInternalDest == null) {
            return List.of();
        }
        List<String> dropped = new ArrayList<>(1);
        if (subId != null && !subId.isBlank()) {
            String dest = internalDestBySubId.remove(subId);
            if (dest != null) {
                int rem = refCountByInternalDest.getOrDefault(dest, 1) - 1;
                if (rem <= 0) {
                    refCountByInternalDest.remove(dest);
                    dropped.add(dest);
                } else {
                    refCountByInternalDest.put(dest, rem);
                }
            }
            return dropped;
        }
        if (internalDest != null && refCountByInternalDest.remove(internalDest) != null) {
            internalDestBySubId.values().removeIf(internalDest::equals);
            dropped.add(internalDest);
        }
        return dropped;
    }

    synchronized List<String> untrackByPrefix(String baseTopic) {
        if (internalDestBySubId == null || refCountByInternalDest == null || refCountByInternalDest.isEmpty()) {
            return List.of();
        }
        String subPrefix = baseTopic + "/";
        List<String> matched = new ArrayList<>(2);
        for (String dest : new ArrayList<>(refCountByInternalDest.keySet())) {
            if (dest.equals(baseTopic) || dest.startsWith(subPrefix)) {
                refCountByInternalDest.remove(dest);
                matched.add(dest);
            }
        }
        if (!matched.isEmpty()) {
            Set<String> matchedSet = new HashSet<>(matched);
            internalDestBySubId.values().removeIf(matchedSet::contains);
        }
        return matched;
    }

    synchronized Set<String> markClosedAndDrainDestinations() {
        // Lock order: `this` (monitor) -> `serialLock`. Never acquire `this` while holding `serialLock`.
        synchronized (serialLock) {
            serialClosed = true;
            pendingSendCount = 0;
            pendingSubCount = 0;
            if (pendingSerial != null) {
                pendingSerial.clear();
                pendingSerial = null;
            }
        }
        if (closed) {
            return Set.of();
        }
        closed = true;
        if (refCountByInternalDest == null || refCountByInternalDest.isEmpty()) {
            internalDestBySubId = null;
            refCountByInternalDest = null;
            return Set.of();
        }
        Set<String> copy = Set.copyOf(refCountByInternalDest.keySet());
        internalDestBySubId = null;
        refCountByInternalDest = null;
        return copy;
    }

    /**
     * Zero-copy broadcast send using Netty's {@link ByteBuf#retainedDuplicate()} and
     * {@link Channel#voidPromise()} when backed by Netty. Reports {@link WriteResult#UNWRITABLE}
     * when the 512 KiB outbound watermark is exceeded so the caller can disconnect slow consumers
     * on durable topics (triggering client reconnect + missed-message backfill).
     */
    WriteResult writeSharedFrame(ByteBuf sharedBuf, String fallbackJson) {
        if (nettyChannel != null) {
            if (!nettyChannel.isActive()) {
                return WriteResult.CLOSED;
            }
            if (!nettyChannel.isWritable()) {
                return WriteResult.UNWRITABLE;
            }
            nettyChannel.writeAndFlush(
                    new TextWebSocketFrame(sharedBuf.retainedDuplicate()),
                    nettyChannel.voidPromise());
            return WriteResult.WRITTEN;
        }
        if (!session.isOpen()) {
            return WriteResult.CLOSED;
        }
        session.sendAsync(fallbackJson);
        return WriteResult.WRITTEN;
    }

    public WriteResult sendText(String json) {
        if (nettyChannel != null) {
            if (!nettyChannel.isActive()) {
                return WriteResult.CLOSED;
            }
            if (!nettyChannel.isWritable()) {
                return WriteResult.UNWRITABLE;
            }
            ByteBufAllocator alloc = nettyChannel.alloc();
            if (alloc == null) {
                alloc = ByteBufAllocator.DEFAULT;
            }
            ByteBuf buf = alloc.directBuffer(ByteBufUtil.utf8MaxBytes(json));
            boolean handedOff = false;
            try {
                ByteBufUtil.writeUtf8(buf, json);
                var frame = new TextWebSocketFrame(buf);
                // Netty's writeAndFlush takes ownership of `frame` (and releases it on failure).
                handedOff = true;
                nettyChannel.writeAndFlush(frame, nettyChannel.voidPromise());
            } finally {
                if (!handedOff) {
                    buf.release();
                }
            }
            return WriteResult.WRITTEN;
        }
        if (!session.isOpen()) {
            return WriteResult.CLOSED;
        }
        session.sendAsync(json);
        return WriteResult.WRITTEN;
    }

    public void close(CloseReason reason) {
        try {
            if (session.isOpen()) {
                session.close(reason);
            }
        } catch (Exception ignored) {
            // Socket may already have closed concurrently.
        }
    }

    /**
     * Sends a WebSocket close frame and schedules a hard Netty channel close after 2 seconds so a
     * stalled peer that refuses to read TCP cannot pin its outbound write buffer indefinitely.
     */
    public void closeAndForceDrop(CloseReason reason) {
        close(reason);
        if (nettyChannel != null && nettyChannel.isOpen()) {
            try {
                nettyChannel.eventLoop().schedule(() -> {
                    if (nettyChannel.isOpen()) {
                        nettyChannel.close();
                    }
                }, 2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                if (nettyChannel.isOpen()) {
                    nettyChannel.close();
                }
            }
        }
    }

    public enum WriteResult { WRITTEN, CLOSED, UNWRITABLE }

    enum TrackStatus { OK, ALREADY_SUBSCRIBED, CAP_EXCEEDED, CLOSED }

    record TrackResult(TrackStatus status, boolean newlySubscribed, @Nullable String droppedPreviousDest) {
        static final TrackResult ALREADY_SUBSCRIBED = new TrackResult(TrackStatus.ALREADY_SUBSCRIBED, false, null);
        static final TrackResult CAP_EXCEEDED = new TrackResult(TrackStatus.CAP_EXCEEDED, false, null);
        static final TrackResult CLOSED = new TrackResult(TrackStatus.CLOSED, false, null);
    }
}
