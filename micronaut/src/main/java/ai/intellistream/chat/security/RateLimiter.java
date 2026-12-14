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

import io.micronaut.context.annotation.Value;
import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * In-memory sliding-window-counter rate limiter scoped per {@code (key, action, windowNanos)}.
 */
@Singleton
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
    private final boolean enabled;

    @Inject
    public RateLimiter(@Value("${ichat.ratelimit.enabled:true}") boolean enabled) {
        this.enabled = enabled;
    }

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

    @Scheduled(fixedDelay = "2m")
    void prune() {
        var now = System.nanoTime();
        for (var key : windows.keySet()) {
            windows.computeIfPresent(key, (k, bucket) -> bucket.isExpired(now) ? null : bucket);
        }
    }
}
