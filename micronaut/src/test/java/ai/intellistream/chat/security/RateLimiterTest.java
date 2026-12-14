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

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterTest {

    @Test
    void isolatesDifferentWindowDurationsUnderSameActionName() {
        var limiter = new RateLimiter(true);
        assertThat(limiter.tryAcquire("alice", "create", 1, Duration.ofMinutes(1))).isTrue();
        assertThat(limiter.tryAcquire("alice", "create", 1, Duration.ofMinutes(1))).isFalse();
        // Hourly window under the same action must stay independent.
        assertThat(limiter.tryAcquire("alice", "create", 5, Duration.ofHours(1))).isTrue();
    }

    @Test
    void isOverLimitDoesNotConsumeBudget() {
        var limiter = new RateLimiter(true);
        assertThat(limiter.isOverLimit("ip-1", "bad-key", 2, Duration.ofMinutes(1))).isFalse();
        assertThat(limiter.tryAcquire("ip-1", "bad-key", 2, Duration.ofMinutes(1))).isTrue();
        assertThat(limiter.isOverLimit("ip-1", "bad-key", 2, Duration.ofMinutes(1))).isFalse();
        assertThat(limiter.tryAcquire("ip-1", "bad-key", 2, Duration.ofMinutes(1))).isTrue();
        assertThat(limiter.isOverLimit("ip-1", "bad-key", 2, Duration.ofMinutes(1))).isTrue();
    }

    @Test
    void disabledLimiterAlwaysAllows() {
        var limiter = new RateLimiter(false);
        for (int i = 0; i < 50; i++) {
            assertThat(limiter.tryAcquire("u", "act", 1, Duration.ofMinutes(1))).isTrue();
        }
        assertThat(limiter.isOverLimit("u", "act", 1, Duration.ofMinutes(1))).isFalse();
    }
}
