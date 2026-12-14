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

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterTest {

    @Test
    void enforcesLimitWithinWindowAndDoesNotCountRejections() {
        var limiter = new RateLimiter();
        var window = Duration.ofSeconds(10);
        assertThat(limiter.tryAcquire("alice", "send", 3, window)).isTrue();
        assertThat(limiter.tryAcquire("alice", "send", 3, window)).isTrue();
        assertThat(limiter.tryAcquire("alice", "send", 3, window)).isTrue();
        assertThat(limiter.tryAcquire("alice", "send", 3, window)).isFalse();
        assertThat(limiter.tryAcquire("alice", "send", 3, window)).isFalse();
        // Distinct key or action has its own independent bucket.
        assertThat(limiter.tryAcquire("bob", "send", 3, window)).isTrue();
        assertThat(limiter.tryAcquire("alice", "typing", 3, window)).isTrue();
    }

    @Test
    void recoversAfterWindowElapsesAndPrunesIdleBuckets() throws Exception {
        var limiter = new RateLimiter();
        var window = Duration.ofMillis(40);
        assertThat(limiter.tryAcquire("alice", "ping", 2, window)).isTrue();
        assertThat(limiter.tryAcquire("alice", "ping", 2, window)).isTrue();
        assertThat(limiter.tryAcquire("alice", "ping", 2, window)).isFalse();

        // Wait > 2 full windows so both sliding counter recovery and prune eligibility trigger.
        Thread.sleep(100);
        assertThat(limiter.tryAcquire("alice", "ping", 2, window)).isTrue();

        Thread.sleep(100);
        limiter.prune();
        var map = (Map<?, ?>) ReflectionTestUtils.getField(limiter, "windows");
        assertThat(map).isEmpty();
    }

    @Test
    void disabledLimiterAlwaysAllows() {
        var limiter = new RateLimiter();
        ReflectionTestUtils.setField(limiter, "enabled", false);
        for (int i = 0; i < 20; i++) {
            assertThat(limiter.tryAcquire("alice", "send", 1, Duration.ofMinutes(1))).isTrue();
        }
    }

    @Test
    void alternatingWindowsOnSameKeyAndActionStayIndependentAndReachBothLimits() {
        var limiter = new RateLimiter();
        var perMinute = Duration.ofMinutes(1);
        var perHour = Duration.ofHours(1);

        // Mirrors ChannelRestController.create (20/min) + ChannelService.requireMayCreateChannel (10/hr)
        // sharing ("alice", "channel-create"). Alternating windows must not reset each other.
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire("alice", "channel-create", 20, perMinute)).isTrue();
            assertThat(limiter.tryAcquire("alice", "channel-create", 10, perHour)).isTrue();
        }

        // Hourly budget is now spent; per-minute budget still has 10 tokens left.
        assertThat(limiter.isOverLimit("alice", "channel-create", 10, perHour)).isTrue();
        assertThat(limiter.isOverLimit("alice", "channel-create", 20, perMinute)).isFalse();
        assertThat(limiter.tryAcquire("alice", "channel-create", 10, perHour)).isFalse();

        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire("alice", "channel-create", 20, perMinute)).isTrue();
            assertThat(limiter.tryAcquire("alice", "channel-create", 10, perHour)).isFalse();
        }

        // Now the per-minute budget is also exhausted.
        assertThat(limiter.isOverLimit("alice", "channel-create", 20, perMinute)).isTrue();
        assertThat(limiter.tryAcquire("alice", "channel-create", 20, perMinute)).isFalse();
    }

    @Test
    void pruneExpiresShortWindowWithoutClearingLongWindowForSameKeyAndAction() throws Exception {
        var limiter = new RateLimiter();
        var shortWin = Duration.ofMillis(40);
        var longWin = Duration.ofHours(1);

        assertThat(limiter.tryAcquire("alice", "channel-create", 1, shortWin)).isTrue();
        assertThat(limiter.tryAcquire("alice", "channel-create", 1, longWin)).isTrue();
        assertThat(limiter.isOverLimit("alice", "channel-create", 1, shortWin)).isTrue();
        assertThat(limiter.isOverLimit("alice", "channel-create", 1, longWin)).isTrue();

        Thread.sleep(100);
        limiter.prune();

        var map = (Map<?, ?>) ReflectionTestUtils.getField(limiter, "windows");
        assertThat(map).hasSize(1);
        assertThat(limiter.isOverLimit("alice", "channel-create", 1, shortWin)).isFalse();
        assertThat(limiter.isOverLimit("alice", "channel-create", 1, longWin)).isTrue();
    }
}
