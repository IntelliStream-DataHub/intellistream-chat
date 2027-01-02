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

import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.PresenceService;
import ai.intellistream.chat.service.PresenceTracker;
import io.micronaut.json.tree.JsonNode;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;

/**
 * Handles client real-input activity pings ({@code /app/presence/activity}) rate-limited at
 * 60/min per user (matching Spring's {@code PresenceWebSocketController}). Pure in-memory on the
 * Netty event loop: updates {@link PresenceTracker} and enqueues the username on the batched
 * {@link PresenceBroadcaster} (which computes fresh state off the event loop at flush time).
 */
@Singleton
public class PresenceWsAppHandler implements WsAppHandler {

    public static final String DEST_ACTIVITY = "/app/presence/activity";
    private static final int ACTIVITY_LIMIT_PER_MIN = 60;
    private static final Duration ACTIVITY_WINDOW = Duration.ofMinutes(1);

    private final PresenceTracker tracker;
    private final PresenceService presenceService;
    private final PresenceBroadcaster broadcaster;
    private final PresenceSweepScheduler sweepScheduler;
    private final RateLimiter rateLimiter;

    public PresenceWsAppHandler(PresenceTracker tracker,
                                PresenceService presenceService,
                                PresenceBroadcaster broadcaster,
                                PresenceSweepScheduler sweepScheduler,
                                RateLimiter rateLimiter) {
        this.tracker = tracker;
        this.presenceService = presenceService;
        this.broadcaster = broadcaster;
        this.sweepScheduler = sweepScheduler;
        this.rateLimiter = rateLimiter;
    }

    @Override
    public boolean supports(String destination) {
        return DEST_ACTIVITY.equals(destination);
    }

    @Override
    public boolean isBlocking() {
        return false;
    }

    @Override
    public void handle(WsClient client, String destination, @Nullable JsonNode body) {
        if (!rateLimiter.tryAcquire(client.username(), "presence-activity", ACTIVITY_LIMIT_PER_MIN, ACTIVITY_WINDOW)) {
            return;
        }
        Instant now = Instant.now();
        boolean wasIdle = tracker.isIdle(client.username(), presenceService.awayThreshold(), now);
        tracker.noteActivity(client.username(), now);
        client.updateLastInputAt(now);
        sweepScheduler.clearAnnounced(client.username());
        if (wasIdle) {
            broadcaster.publish(client.username());
        }
    }
}
