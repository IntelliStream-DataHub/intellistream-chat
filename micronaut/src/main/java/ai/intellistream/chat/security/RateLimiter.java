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

package ai.intellistream.chat.security;

import ai.intellistream.chat.domain.User;
import io.micronaut.context.annotation.Value;
import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory sliding-window-counter rate limiter scoped per {@code (key, action, windowNanos)}.
 *
 * <p>Uses a lock-free {@link ConcurrentHashMap#get} fast path + per-bucket monitor (coordinating
 * expiration via a {@code removed} flag checked under the same monitor) to eliminate per-call
 * lambda/array allocations and hash-bin contention. When the table reaches {@code maxBuckets},
 * expired buckets are pruned first and — if still full — the oldest entries by
 * {@code lastSeenNanos} are evicted down to 75% capacity so memory stays approximately bounded.
 */
@Singleton
public class RateLimiter {

    static final int DEFAULT_MAX_BUCKETS = 200_000;

    private record BucketKey(String key, String action, long windowNanos) {}

    private static final class Bucket {
        final long windowNanos;
        long windowStart;
        int prevCount;
        int currCount;
        volatile long lastSeenNanos;
        boolean removed;

        Bucket(long windowNanos, long now) {
            this.windowNanos = windowNanos;
            this.windowStart = now;
            this.lastSeenNanos = now;
        }

        boolean tryAcquire(long now, int limit) {
            return check(now, limit, true);
        }

        boolean isOverLimit(long now, int limit) {
            return !check(now, limit, false);
        }

        private boolean check(long now, int limit, boolean consume) {
            long elapsed = now - windowStart;
            if (elapsed >= windowNanos * 2) {
                if (!consume) {
                    return true;
                }
                windowStart = now;
                prevCount = 0;
                currCount = 0;
                elapsed = 0;
            } else if (elapsed >= windowNanos) {
                // elapsed is in [windowNanos, 2 * windowNanos), so exactly one window elapsed.
                if (consume) {
                    windowStart += windowNanos;
                    prevCount = currCount;
                    currCount = 0;
                    elapsed = now - windowStart;
                } else {
                    long projectedElapsed = elapsed - windowNanos;
                    double weight = (double) (windowNanos - projectedElapsed) / (double) windowNanos;
                    return currCount * weight < limit;
                }
            }
            double weight = (double) (windowNanos - elapsed) / (double) windowNanos;
            double effective = currCount + prevCount * weight;
            if (consume) {
                lastSeenNanos = now;
            }
            if (effective >= limit) {
                return false;
            }
            if (consume) {
                currCount++;
            }
            return true;
        }

        boolean isExpired(long now) {
            return (now - lastSeenNanos) >= windowNanos * 2;
        }
    }

    private final ConcurrentMap<BucketKey, Bucket> windows = new ConcurrentHashMap<>();
    private final AtomicBoolean evicting = new AtomicBoolean();
    private final boolean enabled;
    private final int maxBuckets;

    @Inject
    public RateLimiter(@Value("${ichat.ratelimit.enabled:true}") boolean enabled,
                       @Value("${ichat.ratelimit.max-buckets:200000}") int maxBuckets) {
        this.enabled = enabled;
        this.maxBuckets = Math.max(1024, maxBuckets);
    }

    public RateLimiter(boolean enabled) {
        this(enabled, DEFAULT_MAX_BUCKETS);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int bucketCount() {
        return windows.size();
    }

    public boolean tryAcquire(User user, String action, int limit, Duration window) {
        return tryAcquire(user.rateLimitKey(), action, limit, window);
    }

    public boolean tryAcquire(String key, String action, int limit, Duration window) {
        if (!enabled) return true;
        long winNanos = Math.max(1L, window.toNanos());
        var bucketKey = new BucketKey(key, action, winNanos);
        long now = System.nanoTime();
        while (true) {
            Bucket bucket = windows.get(bucketKey);
            if (bucket == null) {
                if (windows.size() >= maxBuckets) {
                    evictToTarget(now);
                }
                Bucket created = new Bucket(winNanos, now);
                Bucket existing = windows.putIfAbsent(bucketKey, created);
                bucket = existing != null ? existing : created;
            }
            synchronized (bucket) {
                if (bucket.removed) {
                    // Racing prune()/evict() retired this bucket; re-insert on next iteration.
                    continue;
                }
                return bucket.tryAcquire(now, limit);
            }
        }
    }

    public boolean isOverLimit(String key, String action, int limit, Duration window) {
        if (!enabled) return false;
        long winNanos = Math.max(1L, window.toNanos());
        var bucketKey = new BucketKey(key, action, winNanos);
        Bucket bucket = windows.get(bucketKey);
        if (bucket == null) {
            return false;
        }
        long now = System.nanoTime();
        synchronized (bucket) {
            if (bucket.removed) {
                return false;
            }
            return bucket.isOverLimit(now, limit);
        }
    }

    @Scheduled(fixedDelay = "2m")
    void prune() {
        pruneExpired(System.nanoTime());
    }

    private void evictToTarget(long now) {
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            pruneExpired(now);
            int target = maxBuckets - Math.max(1, maxBuckets / 4);
            int excess = windows.size() - target;
            if (excess <= 0) {
                return;
            }
            // Snapshot (key, lastSeenNanos) and evict oldest entries first so active users'
            // windows are preserved ahead of idle/one-shot keys.
            record Candidate(BucketKey key, long lastSeenNanos) {}
            var snapshot = new ArrayList<Candidate>(windows.size());
            for (var entry : windows.entrySet()) {
                snapshot.add(new Candidate(entry.getKey(), entry.getValue().lastSeenNanos));
            }
            snapshot.sort(Comparator.comparingLong(Candidate::lastSeenNanos));
            int toDrop = Math.min(excess, snapshot.size());
            for (int i = 0; i < toDrop; i++) {
                windows.computeIfPresent(snapshot.get(i).key(), (k, current) -> {
                    synchronized (current) {
                        current.removed = true;
                        return null;
                    }
                });
            }
        } finally {
            evicting.set(false);
        }
    }

    private void pruneExpired(long now) {
        for (var entry : windows.entrySet()) {
            Bucket bucket = entry.getValue();
            if (!bucket.isExpired(now)) {
                continue;
            }
            windows.computeIfPresent(entry.getKey(), (k, current) -> {
                synchronized (current) {
                    if (current.isExpired(now)) {
                        current.removed = true;
                        return null;
                    }
                    return current;
                }
            });
        }
    }
}
