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

import io.micronaut.context.annotation.Value;
import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Sharded JDBC write-behind batching for channel message {@code INSERT}s with lock-free sequence
 * block allocation, background prefetch, commit-before-broadcast ordering, and row-by-row fallback
 * on partial batch failure.
 *
 * <p>Ordering &amp; durability invariants:
 * <ul>
 *   <li>Both the flusher queues ({@code queues[]}) and post-commit broadcast executors
 *       ({@code broadcasters[]}) are sharded by {@code floorMod(channelId, N)}, preserving strict
 *       per-channel FIFO ordering from enqueue through DB commit to WebSocket broadcast.</li>
 *   <li>{@link Durability#committed()} is invoked only <em>after</em> the Postgres batch commits
 *       (or single-row fallback succeeds), so clients never observe a message that later rolls back.</li>
 *   <li>Unwraps Micronaut's {@code DelegatingDataSource} to open raw JDBC connections directly on
 *       the primary pool without Spring/Micronaut transaction-proxy overhead.</li>
 * </ul>
 */
@Singleton
public class MessageWriteBehind {

    private static final Logger log = LoggerFactory.getLogger(MessageWriteBehind.class);
    private static final String INSERT_SQL =
            "INSERT INTO messages (id, tenant_id, channel_id, author_id, body_markdown, created_at, parent_id) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    private static final String SEQ_BLOCK_SQL =
            "SELECT nextval('messages_id_seq') FROM generate_series(1, ?)";

    public record PendingMessage(long id, long tenantId, long channelId, long authorId, String authorUsername,
                                 String body, Instant createdAt, @Nullable Long parentId,
                                 Durability durability) {}

    public record Stats(long enqueued, long written, long batches, long rejected, long failedRows,
                        int queueDepth) {}

    private record IdBlock(long[] ids, AtomicInteger cursor) {}

    private final DataSource dataSource;
    private final MessageIndexHook messageIndex;
    private final boolean enabled;
    private final int batchSize;
    private final long flushIntervalMillis;
    private final int idBlockSize;
    private final BlockingQueue<PendingMessage>[] queues;
    private final BlockingQueue<List<PendingMessage>> indexQueue;
    private final ExecutorService[] broadcasters;
    private final @Nullable ExecutorService prefetchExecutor;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread[] flushers = new Thread[0];
    private volatile @Nullable Thread indexer;

    private final Object refillLock = new Object();
    private volatile IdBlock idBlock = new IdBlock(new long[0], new AtomicInteger());
    private volatile @Nullable IdBlock prefetchedBlock;
    private final AtomicBoolean prefetchScheduled = new AtomicBoolean(false);

    private final LongAdder enqueued = new LongAdder();
    private final LongAdder written = new LongAdder();
    private final LongAdder batches = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder failedRows = new LongAdder();

    public MessageWriteBehind(DataSource dataSource,
                              @Nullable MessageIndexHook messageIndex,
                              @Value("${ichat.write-behind.enabled:true}") boolean enabled,
                              @Value("${ichat.write-behind.batch-size:256}") int batchSize,
                              @Value("${ichat.write-behind.flush-interval-ms:5}") long flushIntervalMillis,
                              @Value("${ichat.write-behind.queue-capacity:100000}") int queueCapacity,
                              @Value("${ichat.write-behind.id-block-size:4096}") int idBlockSize,
                              @Value("${ichat.write-behind.broadcast-threads:8}") int broadcastThreads,
                              @Value("${ichat.write-behind.flush-threads:4}") int flushThreads) {
        this.dataSource = DelegatingDataSource.unwrapDataSource(dataSource);
        this.messageIndex = messageIndex != null ? messageIndex : MessageIndexHook.NOOP;
        this.enabled = enabled;
        this.batchSize = Math.max(1, batchSize);
        this.flushIntervalMillis = Math.max(1L, flushIntervalMillis);
        this.idBlockSize = Math.max(1, idBlockSize);

        if (enabled) {
            int shards = Math.max(1, flushThreads);
            int perShard = Math.max(1024, queueCapacity / shards);
            @SuppressWarnings("unchecked")
            BlockingQueue<PendingMessage>[] shardQueues = new BlockingQueue[shards];
            for (int i = 0; i < shards; i++) {
                shardQueues[i] = new LinkedBlockingQueue<>(perShard);
            }
            this.queues = shardQueues;
            this.indexQueue = new LinkedBlockingQueue<>(1024);

            int workers = Math.max(1, broadcastThreads);
            this.broadcasters = new ExecutorService[workers];
            for (int i = 0; i < workers; i++) {
                int idx = i;
                var exec = new ThreadPoolExecutor(
                        1, 1, 60L, TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(16_384),
                        r -> new Thread(r, "message-broadcast-" + idx),
                        (r, pool) -> {
                            if (pool.isShutdown()) {
                                throw new RejectedExecutionException("broadcaster shut down");
                            }
                            try {
                                pool.getQueue().put(r);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new RejectedExecutionException("interrupted waiting for broadcaster queue", ie);
                            }
                        });
                exec.allowCoreThreadTimeOut(true);
                this.broadcasters[i] = exec;
            }
            this.prefetchExecutor = Executors.newSingleThreadExecutor(r -> {
                var t = new Thread(r, "message-id-prefetch");
                t.setDaemon(true);
                return t;
            });
        } else {
            @SuppressWarnings("unchecked")
            BlockingQueue<PendingMessage>[] emptyQueues = new BlockingQueue[0];
            this.queues = emptyQueues;
            this.indexQueue = new LinkedBlockingQueue<>(1);
            this.broadcasters = new ExecutorService[0];
            this.prefetchExecutor = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long nextMessageId() {
        while (true) {
            var block = idBlock;
            int slot = block.cursor().getAndIncrement();
            int len = block.ids().length;
            if (slot < len) {
                if (len > 4 && slot == (len * 3) / 4 && prefetchedBlock == null
                        && prefetchExecutor != null
                        && prefetchScheduled.compareAndSet(false, true)) {
                    prefetchExecutor.execute(this::prefetchNextBlock);
                }
                return block.ids()[slot];
            }
            refill(block);
        }
    }

    public boolean enqueue(PendingMessage message) {
        if (!enabled || !running.get()) {
            return false;
        }
        if (!shardFor(message.channelId()).offer(message)) {
            rejected.increment();
            return false;
        }
        enqueued.increment();
        return true;
    }

    public Stats stats() {
        int depth = 0;
        for (var shard : queues) {
            depth += shard.size();
        }
        return new Stats(enqueued.sum(), written.sum(), batches.sum(), rejected.sum(),
                failedRows.sum(), depth);
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            log.info("Message write-behind batching disabled; every post commits synchronously");
            return;
        }
        running.set(true);
        var started = new Thread[queues.length];
        for (int i = 0; i < queues.length; i++) {
            int shard = i;
            started[i] = startThread(() -> drainLoop(shard), "message-write-behind-" + shard);
        }
        this.flushers = started;
        this.indexer = startThread(this::indexLoop, "message-indexer");
    }

    @PreDestroy
    void stop() {
        if (prefetchExecutor != null) {
            prefetchExecutor.shutdownNow();
        }
        if (!running.compareAndSet(true, false)) {
            shutdownBroadcasters();
            return;
        }
        // Let flushers finish any in-flight DB batch and exit naturally once running=false
        // (within flushIntervalMillis) instead of interrupting them mid-getConnection/commit.
        // Use a single shared deadline across all flushers so a DB outage doesn't multiply timeouts.
        joinAllGracefully(flushers, TimeUnit.SECONDS.toNanos(30));
        for (int shard = 0; shard < queues.length; shard++) {
            flushRemaining(shard);
        }
        if (indexer != null) {
            joinAllGracefully(new Thread[]{indexer}, TimeUnit.SECONDS.toNanos(10));
        }
        drainIndexQueue();
        shutdownBroadcasters();
        log.info("Message write-behind stopped: enqueued={} written={} batches={} rejected={} failedRows={}",
                enqueued.sum(), written.sum(), batches.sum(), rejected.sum(), failedRows.sum());
    }

    private void prefetchNextBlock() {
        try {
            if (prefetchedBlock == null) {
                prefetchedBlock = fetchBlock();
            }
        } catch (RuntimeException e) {
            log.debug("Background id-block prefetch failed; will fetch synchronously on refill", e);
        } finally {
            prefetchScheduled.set(false);
        }
    }

    private void refill(IdBlock exhausted) {
        synchronized (refillLock) {
            if (idBlock != exhausted) {
                return;
            }
            var ready = prefetchedBlock;
            if (ready != null) {
                prefetchedBlock = null;
                idBlock = ready;
                return;
            }
            idBlock = fetchBlock();
        }
    }

    private IdBlock fetchBlock() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(SEQ_BLOCK_SQL)) {
            ps.setInt(1, idBlockSize);
            try (ResultSet rs = ps.executeQuery()) {
                long[] out = new long[idBlockSize];
                int i = 0;
                while (rs.next() && i < out.length) {
                    out[i++] = rs.getLong(1);
                }
                if (i == 0) {
                    throw new IllegalStateException("messages_id_seq returned no values");
                }
                return new IdBlock(i == out.length ? out : Arrays.copyOf(out, i), new AtomicInteger());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to fetch message id block", e);
        }
    }

    private BlockingQueue<PendingMessage> shardFor(long channelId) {
        return queues[(int) Math.floorMod(channelId, queues.length)];
    }

    private static Thread startThread(Runnable body, String name) {
        var thread = new Thread(body, name);
        thread.setDaemon(false);
        thread.start();
        return thread;
    }

    private static void joinAllGracefully(Thread[] threads, long graceNanos) {
        if (threads == null || threads.length == 0) return;
        long graceDeadline = System.nanoTime() + graceNanos;
        try {
            for (var thread : threads) {
                if (thread == null || !thread.isAlive()) continue;
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(graceDeadline - System.nanoTime());
                if (remainingMs > 0) {
                    thread.join(remainingMs);
                }
            }
            boolean anyAlive = false;
            for (var thread : threads) {
                if (thread != null && thread.isAlive()) {
                    log.warn("Thread {} did not exit within graceful shutdown window; interrupting", thread.getName());
                    thread.interrupt();
                    anyAlive = true;
                }
            }
            if (anyAlive) {
                long interruptDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                for (var thread : threads) {
                    if (thread == null || !thread.isAlive()) continue;
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(interruptDeadline - System.nanoTime());
                    if (remainingMs > 0) {
                        thread.join(remainingMs);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void shutdownBroadcasters() {
        for (var broadcaster : broadcasters) {
            broadcaster.shutdown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (var broadcaster : broadcasters) {
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            try {
                if (!broadcaster.awaitTermination(remainingMs, TimeUnit.MILLISECONDS)) {
                    broadcaster.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                broadcaster.shutdownNow();
                break;
            }
        }
    }

    private void drainLoop(int shard) {
        var queue = queues[shard];
        var buffer = new ArrayList<PendingMessage>(batchSize);
        while (running.get()) {
            try {
                var first = queue.poll(flushIntervalMillis, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                buffer.add(first);
                queue.drainTo(buffer, batchSize - 1);
                insertBatch(buffer);
                buffer.clear();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                log.error("Write-behind batch failed unexpectedly", e);
                buffer.forEach(row -> row.durability().failed());
                buffer.clear();
            }
        }
    }

    private void flushRemaining(int shard) {
        var queue = queues[shard];
        var buffer = new ArrayList<PendingMessage>(batchSize);
        while (queue.drainTo(buffer, batchSize) > 0) {
            try {
                insertBatch(buffer);
            } catch (RuntimeException e) {
                log.error("Write-behind drain on shutdown failed for {} row(s)", buffer.size(), e);
                buffer.forEach(row -> row.durability().failed());
            }
            buffer.clear();
        }
    }

    private void insertBatch(List<PendingMessage> rows) {
        if (rows.isEmpty()) return;
        List<PendingMessage> durable;
        try {
            executeBatchInsert(rows);
            written.add(rows.size());
            batches.increment();
            durable = List.copyOf(rows);
        } catch (SQLException | RuntimeException batchFailure) {
            log.warn("Write-behind batch of {} row(s) failed; retrying rows individually", rows.size(), batchFailure);
            batches.increment();
            durable = new ArrayList<>(rows.size());
            for (var row : rows) {
                try {
                    executeSingleInsert(row);
                    written.increment();
                    durable.add(row);
                } catch (SQLException | RuntimeException rowFailure) {
                    failedRows.increment();
                    row.durability().failed();
                    log.error("Write-behind dropped message id={} channel={} (not broadcast)",
                            row.id(), row.channelId(), rowFailure);
                }
            }
        }
        publish(durable);
    }

    private void executeBatchInsert(List<PendingMessage> rows) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                for (var row : rows) {
                    bindInsert(ps, row);
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException | RuntimeException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            } finally {
                try {
                    conn.setAutoCommit(prevAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to Hikari
                }
            }
        }
    }

    private void executeSingleInsert(PendingMessage row) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                bindInsert(ps, row);
                ps.executeUpdate();
                if (!autoCommit) {
                    conn.commit();
                }
            } catch (SQLException | RuntimeException ex) {
                if (!autoCommit) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                }
                throw ex;
            }
        }
    }

    private static void bindInsert(PreparedStatement ps, PendingMessage row) throws SQLException {
        ps.setLong(1, row.id());
        ps.setLong(2, row.tenantId());
        ps.setLong(3, row.channelId());
        ps.setLong(4, row.authorId());
        ps.setString(5, row.body());
        ps.setTimestamp(6, Timestamp.from(row.createdAt()));
        if (row.parentId() == null) {
            ps.setNull(7, Types.BIGINT);
        } else {
            ps.setLong(7, row.parentId());
        }
    }

    private void publish(List<PendingMessage> durable) {
        if (durable.isEmpty()) return;
        for (var row : durable) {
            var worker = broadcasters[(int) Math.floorMod(row.channelId(), broadcasters.length)];
            try {
                worker.execute(row.durability()::committed);
            } catch (RejectedExecutionException shuttingDown) {
                row.durability().committed();
            }
        }
        if (!indexQueue.offer(durable)) {
            indexBatch(durable);
        }
    }

    private void indexLoop() {
        while (running.get()) {
            try {
                var batch = indexQueue.poll(flushIntervalMillis * 4, TimeUnit.MILLISECONDS);
                if (batch != null) {
                    indexBatch(batch);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void drainIndexQueue() {
        var pending = new ArrayList<List<PendingMessage>>();
        indexQueue.drainTo(pending);
        pending.forEach(this::indexBatch);
    }

    private void indexBatch(List<PendingMessage> batch) {
        try {
            messageIndex.indexNewChannelMessages(batch.stream()
                    .map(r -> new MessageIndexHook.IndexedMessage(
                            r.id(), r.tenantId(), r.channelId(), r.authorUsername(), r.body(), List.of()))
                    .toList());
        } catch (RuntimeException e) {
            log.warn("Failed to index a batch of {} message(s); reconcile will repair", batch.size(), e);
        }
    }
}
