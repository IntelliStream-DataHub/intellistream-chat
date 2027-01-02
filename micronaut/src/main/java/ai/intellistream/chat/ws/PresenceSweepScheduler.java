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

import ai.intellistream.chat.service.PresenceService;
import ai.intellistream.chat.service.PresenceTracker;
import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Periodically checks online users per tenant every 15 seconds (matching Spring's
 * {@code PresenceAwaySweeper}) and publishes BOTH edges — newly idle (AWAY) AND
 * previously-announced AWAY users whose activity refreshed (e.g. connecting a second device) —
 * via the tenant-partitioned {@link PresenceBroadcaster}.
 */
@Singleton
public class PresenceSweepScheduler {

    private final PresenceTracker tracker;
    private final PresenceService presenceService;
    private final PresenceBroadcaster broadcaster;
    private final Set<Long> announcedAwayUserIds = ConcurrentHashMap.newKeySet();

    public PresenceSweepScheduler(PresenceTracker tracker,
                                  PresenceService presenceService,
                                  PresenceBroadcaster broadcaster) {
        this.tracker = tracker;
        this.presenceService = presenceService;
        this.broadcaster = broadcaster;
    }

    public void clearAnnounced(long userId) {
        if (userId >= 0) {
            announcedAwayUserIds.remove(userId);
        }
    }

    @Scheduled(fixedDelay = "15s")
    public void sweep() {
        var tenantIds = tracker.onlineTenantIds();
        if (tenantIds.isEmpty()) {
            announcedAwayUserIds.clear();
            return;
        }
        Instant now = Instant.now();
        var threshold = presenceService.awayThreshold();
        for (Long tenantId : tenantIds) {
            if (tenantId == null) continue;
            for (Long userId : tracker.onlineUserIdsView(tenantId)) {
                if (userId == null) continue;
                String username = tracker.usernameForOnlineUser(userId);
                if (username == null) continue;
                if (tracker.isIdle(userId, threshold, now)) {
                    if (announcedAwayUserIds.add(userId)) {
                        broadcaster.publish(tenantId, username);
                    }
                } else if (announcedAwayUserIds.remove(userId)) {
                    // Announce return to ACTIVE (e.g. user opened a second device while first was AWAY)
                    broadcaster.publish(tenantId, username);
                }
            }
        }
        announcedAwayUserIds.removeIf(uid -> !tracker.isOnline(uid));
    }
}
