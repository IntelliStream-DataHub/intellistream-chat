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

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * In-memory sliding-window-counter rate limiter scoped per (key, action, window).
 *
 * <p>Uses a constant-size primitive bucket (previous + current window counters) rather than a
 * {@code Deque<Long>} of boxed timestamps: each bucket stays ~48 bytes regardless of {@code limit}
 * (avoiding hundreds of megabytes of boxed {@code Long}s for high-limit buckets like
 * {@code ws-subscribe} at 100k concurrent sessions), and prunes using each bucket's own window
 * duration. Including the window in the bucket identity keeps callers that layer two windows
 * under one action name (for example a per-minute burst cap and an hourly cap) independent
 * instead of resetting each other's counters.
 */
@Component
public class RateLimiter {

    private record BucketKey(String key, String action, long windowNanos) {}

    private static final class Bucket {
        final long windowNanos;
        long windowStart;
        int prevCount;
        int currCount;
        long lastSeenNanos;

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
                long steps = elapsed / windowNanos;
                if (consume) {
                    windowStart += steps * windowNanos;
                    prevCount = steps == 1 ? currCount : 0;
                    currCount = 0;
                    elapsed = now - windowStart;
                } else {
                    int projectedPrev = steps == 1 ? currCount : 0;
                    long projectedElapsed = elapsed - steps * windowNanos;
                    double weight = (double) (windowNanos - projectedElapsed) / (double) windowNanos;
                    return projectedPrev * weight < limit;
                }
            }
            // Weighted sliding-window estimate: currCount + prevCount * remaining fraction of prior window.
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

    @org.springframework.beans.factory.annotation.Value("${ichat.ratelimit.enabled:true}")
    private boolean enabled = true;

    public boolean isEnabled() {
        return enabled;
    }

    public boolean tryAcquire(String key, String action, int limit, Duration window) {
        if (!enabled) return true;
        var winNanos = Math.max(1L, window.toNanos());
        var bucketKey = new BucketKey(key, action, winNanos);
        var now = System.nanoTime();
        var allowed = new boolean[1];
        windows.compute(bucketKey, (k, bucket) -> {
            if (bucket == null) {
                bucket = new Bucket(winNanos, now);
            }
            allowed[0] = bucket.tryAcquire(now, limit);
            return bucket;
        });
        return allowed[0];
    }

    /**
     * Read-only check for whether {@code (key, action, window)} has already exhausted its budget
     * without consuming a token or allocating a bucket. Useful for blocking repeated
     * invalid-credential floods before hitting the database while leaving valid requests unmetered
     * by the failure bucket.
     */
    public boolean isOverLimit(String key, String action, int limit, Duration window) {
        if (!enabled) return false;
        var winNanos = Math.max(1L, window.toNanos());
        var bucketKey = new BucketKey(key, action, winNanos);
        if (!windows.containsKey(bucketKey)) {
            return false;
        }
        var now = System.nanoTime();
        var over = new boolean[1];
        windows.computeIfPresent(bucketKey, (k, bucket) -> {
            over[0] = bucket.isOverLimit(now, limit);
            return bucket;
        });
        return over[0];
    }

    /** Drop buckets idle for at least two full windows of their own duration. */
    @Scheduled(fixedDelay = 2 * 60 * 1000L)
    void prune() {
        var now = System.nanoTime();
        for (var key : windows.keySet()) {
            windows.computeIfPresent(key, (k, bucket) -> bucket.isExpired(now) ? null : bucket);
        }
    }
}
