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

import ai.intellistream.chat.domain.Channel;
import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

/**
 * Hot-path cache for channel metadata, positive write-access decisions, and channel member
 * username sets. Coalesces concurrent misses off-lock and guards writes with a monotonic
 * invalidation version so a racing pre-eviction load can never repopulate stale access data.
 *
 * <p>Positive write-access entries are indexed two-level ({@code channelId -> (userId -> expiry)})
 * so hot-path {@link #hasWriteAccess(long, long)} lookups allocate zero composite keys and
 * {@link #evictChannel(long)} runs in O(1) instead of scanning the entire cache under lock.
 */
@Singleton
public class ChannelAccessCache {

    private final ConcurrentHashMap<Long, Entry<Channel>> channels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ConcurrentHashMap<Long, Long>> writeAccessByChannel =
            new ConcurrentHashMap<>();
    private final AtomicInteger writeAccessCount = new AtomicInteger();
    private final ConcurrentHashMap<Long, Entry<Set<String>>> memberUsernames = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CompletableFuture<Channel>> inFlightChannels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CompletableFuture<Set<String>>> inFlightMembers = new ConcurrentHashMap<>();
    private final AtomicLong invalidationVersion = new AtomicLong();
    private final Object cacheWriteLock = new Object();

    private final long ttlNanos;
    private final int maxEntries;

    public ChannelAccessCache(@Value("${ichat.cache.channel-ttl-seconds:60}") long ttlSeconds,
                              @Value("${ichat.cache.max-entries:100000}") int maxEntries) {
        this.ttlNanos = Math.max(1L, ttlSeconds) * 1_000_000_000L;
        this.maxEntries = Math.max(1024, maxEntries);
    }

    public long currentVersion() {
        return invalidationVersion.get();
    }

    public int writeAccessSize() {
        return writeAccessCount.get();
    }

    public Channel channel(long channelId, LongFunction<Channel> loader) {
        long now = System.nanoTime();
        var hit = channels.get(channelId);
        if (hit != null && hit.expiresAt - now > 0) {
            return hit.value;
        }
        var ours = new CompletableFuture<Channel>();
        var existing = inFlightChannels.putIfAbsent(channelId, ours);
        if (existing != null) {
            return joinUnwrapped(existing);
        }
        long ver = invalidationVersion.get();
        try {
            var loaded = loader.apply(channelId);
            synchronized (cacheWriteLock) {
                if (invalidationVersion.get() == ver) {
                    long t = System.nanoTime();
                    if (channels.size() >= maxEntries) {
                        evictChannels(t);
                    }
                    channels.put(channelId, new Entry<>(loaded, t + ttlNanos));
                }
            }
            ours.complete(loaded);
            return loaded;
        } catch (Throwable ex) {
            ours.completeExceptionally(ex);
            throw ex;
        } finally {
            inFlightChannels.remove(channelId, ours);
        }
    }

    public boolean hasWriteAccess(long channelId, long userId) {
        var perChannel = writeAccessByChannel.get(channelId);
        if (perChannel == null) return false;
        var until = perChannel.get(userId);
        return until != null && until - System.nanoTime() > 0;
    }

    public void rememberWriteAccess(long channelId, long userId) {
        rememberWriteAccess(channelId, userId, invalidationVersion.get());
    }

    public void rememberWriteAccess(long channelId, long userId, long expectedVersion) {
        synchronized (cacheWriteLock) {
            if (invalidationVersion.get() != expectedVersion) {
                return;
            }
            long now = System.nanoTime();
            if (writeAccessCount.get() >= maxEntries) {
                evictWriteAccess(now);
            }
            var perChannel = writeAccessByChannel.computeIfAbsent(channelId, k -> new ConcurrentHashMap<>(8));
            if (perChannel.put(userId, now + ttlNanos) == null) {
                writeAccessCount.incrementAndGet();
            }
        }
    }

    public Set<String> memberUsernames(long channelId, LongFunction<Set<String>> loader) {
        long now = System.nanoTime();
        var hit = memberUsernames.get(channelId);
        if (hit != null && hit.expiresAt - now > 0) {
            return hit.value;
        }
        var ours = new CompletableFuture<Set<String>>();
        var existing = inFlightMembers.putIfAbsent(channelId, ours);
        if (existing != null) {
            return joinUnwrapped(existing);
        }
        long ver = invalidationVersion.get();
        try {
            var loaded = loader.apply(channelId);
            var safe = loaded == null ? Set.<String>of() : loaded;
            synchronized (cacheWriteLock) {
                if (invalidationVersion.get() == ver) {
                    long t = System.nanoTime();
                    if (memberUsernames.size() >= maxEntries) {
                        evictMemberUsernamesOverflow(t);
                    }
                    memberUsernames.put(channelId, new Entry<>(safe, t + ttlNanos));
                }
            }
            ours.complete(safe);
            return safe;
        } catch (Throwable ex) {
            ours.completeExceptionally(ex);
            throw ex;
        } finally {
            inFlightMembers.remove(channelId, ours);
        }
    }

    public void evictMemberUsernames(long channelId) {
        synchronized (cacheWriteLock) {
            invalidationVersion.incrementAndGet();
            inFlightMembers.remove(channelId);
            memberUsernames.remove(channelId);
        }
    }

    public void evictChannel(long channelId) {
        synchronized (cacheWriteLock) {
            invalidationVersion.incrementAndGet();
            inFlightChannels.remove(channelId);
            inFlightMembers.remove(channelId);
            channels.remove(channelId);
            memberUsernames.remove(channelId);
            var removed = writeAccessByChannel.remove(channelId);
            if (removed != null) {
                writeAccessCount.addAndGet(-removed.size());
            }
        }
    }

    public void evictMember(long channelId, long userId) {
        synchronized (cacheWriteLock) {
            invalidationVersion.incrementAndGet();
            inFlightMembers.remove(channelId);
            var perChannel = writeAccessByChannel.get(channelId);
            if (perChannel != null) {
                if (perChannel.remove(userId) != null) {
                    writeAccessCount.decrementAndGet();
                }
                if (perChannel.isEmpty()) {
                    writeAccessByChannel.remove(channelId, perChannel);
                }
            }
            memberUsernames.remove(channelId);
        }
    }

    public void clear() {
        synchronized (cacheWriteLock) {
            invalidationVersion.incrementAndGet();
            inFlightChannels.clear();
            inFlightMembers.clear();
            channels.clear();
            memberUsernames.clear();
            writeAccessByChannel.clear();
            writeAccessCount.set(0);
        }
    }

    private void evictChannels(long now) {
        channels.entrySet().removeIf(e -> e.getValue().expiresAt - now <= 0);
        if (channels.size() >= maxEntries) {
            int drop = Math.max(1, maxEntries / 4);
            var it = channels.keySet().iterator();
            while (it.hasNext() && drop-- > 0) {
                it.next();
                it.remove();
            }
        }
    }

    private void evictWriteAccess(long now) {
        int live = 0;
        var channelIt = writeAccessByChannel.entrySet().iterator();
        while (channelIt.hasNext()) {
            var chEntry = channelIt.next();
            var perChannel = chEntry.getValue();
            perChannel.entrySet().removeIf(e -> e.getValue() - now <= 0);
            if (perChannel.isEmpty()) {
                channelIt.remove();
            } else {
                live += perChannel.size();
            }
        }
        writeAccessCount.set(live);
        if (live >= maxEntries) {
            int drop = Math.max(1, maxEntries / 4);
            var chIt = writeAccessByChannel.entrySet().iterator();
            while (chIt.hasNext() && drop > 0) {
                var perChannel = chIt.next().getValue();
                if (perChannel.size() <= drop) {
                    drop -= perChannel.size();
                    live -= perChannel.size();
                    chIt.remove();
                } else {
                    var userIt = perChannel.keySet().iterator();
                    while (userIt.hasNext() && drop > 0) {
                        userIt.next();
                        userIt.remove();
                        drop--;
                        live--;
                    }
                    if (perChannel.isEmpty()) {
                        chIt.remove();
                    }
                }
            }
            writeAccessCount.set(Math.max(0, live));
        }
    }

    private void evictMemberUsernamesOverflow(long now) {
        memberUsernames.entrySet().removeIf(e -> e.getValue().expiresAt - now <= 0);
        if (memberUsernames.size() >= maxEntries) {
            int drop = Math.max(1, maxEntries / 4);
            var it = memberUsernames.keySet().iterator();
            while (it.hasNext() && drop-- > 0) {
                it.next();
                it.remove();
            }
        }
    }

    private static <T> T joinUnwrapped(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException ce) {
            if (ce.getCause() instanceof RuntimeException re) throw re;
            if (ce.getCause() instanceof Error err) throw err;
            throw ce;
        }
    }

    private record Entry<T>(T value, long expiresAt) {}
}
