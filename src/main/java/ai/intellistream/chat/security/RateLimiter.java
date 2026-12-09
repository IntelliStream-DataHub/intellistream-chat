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
 * In-memory sliding-window-counter rate limiter scoped per (key, action).
 *
 * <p>Uses a constant-size primitive bucket (previous + current window counters) rather than a
 * {@code Deque<Long>} of boxed timestamps: each bucket stays ~48 bytes regardless of {@code limit}
 * (avoiding hundreds of megabytes of boxed {@code Long}s for high-limit buckets like
 * {@code ws-subscribe} at 100k concurrent sessions), and prunes using each bucket's own window
 * duration.
 */
@Component
public class RateLimiter {

    private static final class Bucket {
        long windowNanos;
        long windowStart;
        int prevCount;
        int currCount;
        long lastSeenNanos;

        Bucket(long windowNanos, long now) {
            this.windowNanos = windowNanos;
            this.windowStart = now;
            this.lastSeenNanos = now;
        }

        boolean tryAcquire(long now, int limit, long winNanos) {
            if (winNanos != this.windowNanos) {
                this.windowNanos = winNanos;
                this.windowStart = now;
                this.prevCount = 0;
                this.currCount = 0;
            }
            long elapsed = now - windowStart;
            if (elapsed >= winNanos * 2) {
                windowStart = now;
                prevCount = 0;
                currCount = 0;
                elapsed = 0;
            } else if (elapsed >= winNanos) {
                long steps = elapsed / winNanos;
                windowStart += steps * winNanos;
                prevCount = steps == 1 ? currCount : 0;
                currCount = 0;
                elapsed = now - windowStart;
            }
            // Weighted sliding-window estimate: currCount + prevCount * remaining fraction of prior window.
            double weight = (double) (winNanos - elapsed) / (double) winNanos;
            double effective = currCount + prevCount * weight;
            lastSeenNanos = now;
            if (effective >= limit) {
                return false;
            }
            currCount++;
            return true;
        }

        boolean isExpired(long now) {
            return (now - lastSeenNanos) >= windowNanos * 2;
        }
    }

    private final ConcurrentMap<String, Bucket> windows = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Value("${ichat.ratelimit.enabled:true}")
    private boolean enabled = true;

    public boolean isEnabled() {
        return enabled;
    }

    public boolean tryAcquire(String key, String action, int limit, Duration window) {
        if (!enabled) return true;
        var bucketKey = key + "|" + action;
        var now = System.nanoTime();
        var winNanos = Math.max(1L, window.toNanos());
        var allowed = new boolean[1];
        windows.compute(bucketKey, (k, bucket) -> {
            if (bucket == null) {
                bucket = new Bucket(winNanos, now);
            }
            allowed[0] = bucket.tryAcquire(now, limit, winNanos);
            return bucket;
        });
        return allowed[0];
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
