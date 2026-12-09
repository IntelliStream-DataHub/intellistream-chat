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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;

/**
 * Hot-path cache for the two lookups every posted message otherwise repeats: "what channel is
 * this?" and "may this user write to it?". Both were a database round trip per message, together
 * roughly 40% of the handler's time under load.
 *
 * <p><b>Why this is safe today, and exactly what that depends on.</b>
 * <ul>
 *   <li>Membership is <b>add-only</b>: {@code join} and {@code invite} add rows, and nothing in the
 *       application removes one short of deleting the whole channel, which evicts. So only
 *       <em>positive</em> write-access answers are cached — a "yes" cannot silently become a "no",
 *       while a user who has just joined is never held back by a cached "no", because negatives are
 *       never stored.</li>
 *   <li>{@link Channel} is immutable after creation — it exposes no setters, so a cached copy
 *       cannot go stale against a rename or a PUBLIC↔PRIVATE flip. This is now enforced by the
 *       type rather than by convention: {@code ChannelImmutabilityTest} fails if a setter
 *       reappears. (It briefly was not true — the fields carried Lombok {@code @Setter} with no
 *       caller, which a source grep for {@code void set} cannot reveal.)</li>
 * </ul>
 *
 * <p><b>Why immutability is load-bearing.</b> The cached {@code Channel} is what
 * {@code StompAuthorizationConfig} hands to {@code ChannelService.requireMember} when authorizing a
 * STOMP SUBSCRIBE, and {@code requireMember} short-circuits to "allowed" for PUBLIC channels. If a
 * channel could be flipped to PRIVATE, a stale cached copy would let a non-member subscribe to it
 * for up to the TTL. So a channel change must go through a {@code ChannelService} method that also
 * calls {@link #evictChannel}; likewise a future membership-removal path must call
 * {@link #evictMember}. The TTL bounds the damage; it is not the guarantee.
 *
 * <p>Entries are capped; on overflow the map is cleared wholesale rather than evicted one by one.
 * Rebuilding costs one query per active channel, which is trivially cheaper than maintaining LRU
 * order on a path this hot.
 */
@Component
public class ChannelAccessCache {

    /** Cached channels, keyed by id. Values are detached entities — read-only, no lazy access. */
    private final ConcurrentHashMap<Long, Entry<Channel>> channels = new ConcurrentHashMap<>();
    /** Cached positive write-access decisions, keyed by (channel, user). */
    private final ConcurrentHashMap<MemberKey, Long> writeAccessUntil = new ConcurrentHashMap<>();
    /** Cached member username sets per channel, for O(1)-subscription /user/queue/channel-alerts. */
    private final ConcurrentHashMap<Long, Entry<java.util.Set<String>>> memberUsernames = new ConcurrentHashMap<>();
    /** Per-key in-flight loaders so concurrent misses coalesce without holding CHM bin locks across DB I/O. */
    private final ConcurrentHashMap<Long, java.util.concurrent.CompletableFuture<Channel>> inFlightChannels =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, java.util.concurrent.CompletableFuture<java.util.Set<String>>> inFlightMembers =
            new ConcurrentHashMap<>();
    /** Monotonic version bumped on every eviction so a pre-eviction load can never write back stale data. */
    private final java.util.concurrent.atomic.AtomicLong invalidationVersion =
            new java.util.concurrent.atomic.AtomicLong();

    private final long ttlNanos;
    private final int maxEntries;

    public ChannelAccessCache(@Value("${ichat.cache.channel-ttl-seconds:60}") long ttlSeconds,
                              @Value("${ichat.cache.max-entries:100000}") int maxEntries) {
        this.ttlNanos = Math.max(1, ttlSeconds) * 1_000_000_000L;
        this.maxEntries = Math.max(1024, maxEntries);
    }

    /** Look up a channel, loading and caching it on a miss (coalescing concurrent misses off-lock). */
    public Channel channel(long channelId, LongFunction<Channel> loader) {
        var now = System.nanoTime();
        var hit = channels.get(channelId);
        if (hit != null && hit.expiresAt - now > 0) {
            return hit.value;
        }
        var ours = new java.util.concurrent.CompletableFuture<Channel>();
        var existing = inFlightChannels.putIfAbsent(channelId, ours);
        if (existing != null) {
            return joinUnwrapped(existing);
        }
        long ver = invalidationVersion.get();
        try {
            var loaded = loader.apply(channelId);
            if (invalidationVersion.get() == ver) {
                long t = System.nanoTime();
                if (channels.size() >= maxEntries) {
                    evictChannels(t);
                }
                channels.put(channelId, new Entry<>(loaded, t + ttlNanos));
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

    /** True when this (channel, user) pair has a cached, unexpired "may write" decision. */
    public boolean hasWriteAccess(long channelId, long userId) {
        var until = writeAccessUntil.get(new MemberKey(channelId, userId));
        return until != null && until - System.nanoTime() > 0;
    }

    /** Record that a user may write to a channel. Only ever called with a verified positive. */
    public void rememberWriteAccess(long channelId, long userId) {
        var now = System.nanoTime();
        if (writeAccessUntil.size() >= maxEntries) {
            evictWriteAccess(now);
        }
        writeAccessUntil.put(new MemberKey(channelId, userId), now + ttlNanos);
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
        writeAccessUntil.entrySet().removeIf(e -> e.getValue() - now <= 0);
        if (writeAccessUntil.size() >= maxEntries) {
            int drop = Math.max(1, maxEntries / 4);
            var it = writeAccessUntil.keySet().iterator();
            while (it.hasNext() && drop-- > 0) {
                it.next();
                it.remove();
            }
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

    /** Look up cached member usernames for a channel, coalescing concurrent misses off-lock. */
    public java.util.Set<String> memberUsernames(long channelId, LongFunction<java.util.Set<String>> loader) {
        var now = System.nanoTime();
        var hit = memberUsernames.get(channelId);
        if (hit != null && hit.expiresAt - now > 0) {
            return hit.value;
        }
        var ours = new java.util.concurrent.CompletableFuture<java.util.Set<String>>();
        var existing = inFlightMembers.putIfAbsent(channelId, ours);
        if (existing != null) {
            return joinUnwrapped(existing);
        }
        long ver = invalidationVersion.get();
        try {
            var loaded = loader.apply(channelId);
            var safe = loaded == null ? java.util.Set.<String>of() : loaded;
            if (invalidationVersion.get() == ver) {
                long t = System.nanoTime();
                if (memberUsernames.size() >= maxEntries) {
                    evictMemberUsernamesOverflow(t);
                }
                memberUsernames.put(channelId, new Entry<>(safe, t + ttlNanos));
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

    /** Drop the cached member-username list for a channel (call on join/invite/leave/kick). */
    public void evictMemberUsernames(long channelId) {
        invalidationVersion.incrementAndGet();
        inFlightMembers.remove(channelId);
        memberUsernames.remove(channelId);
    }

    /** Drop everything cached for a channel — call when the channel itself goes away. */
    public void evictChannel(long channelId) {
        invalidationVersion.incrementAndGet();
        inFlightChannels.remove(channelId);
        inFlightMembers.remove(channelId);
        channels.remove(channelId);
        memberUsernames.remove(channelId);
        writeAccessUntil.keySet().removeIf(key -> key.channelId() == channelId);
    }

    /** Drop one member's cached access — call this if a membership-removal path is ever added. */
    public void evictMember(long channelId, long userId) {
        invalidationVersion.incrementAndGet();
        inFlightMembers.remove(channelId);
        writeAccessUntil.remove(new MemberKey(channelId, userId));
        memberUsernames.remove(channelId);
    }

    /** Visible for tests / operational reset. */
    public void clear() {
        invalidationVersion.incrementAndGet();
        inFlightChannels.clear();
        inFlightMembers.clear();
        channels.clear();
        memberUsernames.clear();
        writeAccessUntil.clear();
    }

    private static <T> T joinUnwrapped(java.util.concurrent.CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (java.util.concurrent.CompletionException ce) {
            if (ce.getCause() instanceof RuntimeException re) throw re;
            if (ce.getCause() instanceof Error err) throw err;
            throw ce;
        }
    }

    private record Entry<T>(T value, long expiresAt) {}

    private record MemberKey(long channelId, long userId) {}
}
