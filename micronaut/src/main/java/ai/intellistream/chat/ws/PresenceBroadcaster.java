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

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.service.PresenceService;
import ai.intellistream.chat.web.dto.PresenceDto;
import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coalesces {@code /topic/presence} updates per tenant over a 500ms window and emits them in JSON
 * array batches of up to {@link #MAX_BATCH_SIZE} (200) DTOs per frame via
 * {@link WsHub#broadcastToTenant(long, String, Object)}, preventing quadratic fan-out during
 * reconnect storms and guaranteeing zero cross-tenant presence leakage.
 *
 * <p>Queues usernames per tenant and computes fresh {@link PresenceDto} snapshots at flush time so
 * an out-of-order disconnect task can never overwrite a fresher reconnect state.
 */
@Singleton
public class PresenceBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(PresenceBroadcaster.class);
    public static final int MAX_BATCH_SIZE = 200;

    private final WsHub hub;
    private final PresenceService presenceService;
    private final ConcurrentHashMap<Long, Set<String>> pendingByTenant = new ConcurrentHashMap<>();

    public PresenceBroadcaster(WsHub hub, PresenceService presenceService) {
        this.hub = hub;
        this.presenceService = presenceService;
    }

    /** Enqueue {@code username} in {@code tenantId} to flush in the next 500ms batch. */
    public void publish(long tenantId, String username) {
        if (username == null || username.isBlank()) return;
        pendingByTenant.compute(tenantId, (tid, set) -> {
            if (set == null) {
                set = ConcurrentHashMap.newKeySet();
            }
            set.add(username);
            return set;
        });
    }

    /** Convenience overload accepting a DTO; still refreshes state at flush time to avoid stale races. */
    public void publish(long tenantId, PresenceDto dto) {
        if (dto != null) {
            publish(tenantId, dto.username());
        }
    }

    /** Convenience overload taking a tenant-scoped {@link User}. */
    public void publish(User user) {
        if (user != null && user.tenantId() != null) {
            publish(user.tenantId(), user.username());
        }
    }

    @Scheduled(fixedDelay = "500ms")
    public void flush() {
        if (pendingByTenant.isEmpty()) {
            return;
        }
        for (Long tenantId : List.copyOf(pendingByTenant.keySet())) {
            List<String> drained = new ArrayList<>();
            pendingByTenant.computeIfPresent(tenantId, (tid, set) -> {
                var it = set.iterator();
                while (it.hasNext()) {
                    drained.add(it.next());
                    it.remove();
                }
                return set.isEmpty() ? null : set;
            });
            if (drained.isEmpty()) {
                continue;
            }
            List<PresenceDto> dtos;
            try {
                dtos = presenceService.presenceFor(tenantId, drained);
            } catch (RuntimeException ex) {
                // Re-queue only this tenant on transient DB failure so other tenants keep flushing.
                pendingByTenant.compute(tenantId, (tid, set) -> {
                    if (set == null) {
                        set = ConcurrentHashMap.newKeySet();
                    }
                    set.addAll(drained);
                    return set;
                });
                log.warn("Presence flush failed for tenant={} ({} user(s)); re-queued for next window: {}",
                        tenantId, drained.size(), ex.getMessage());
                continue;
            }
            for (int from = 0; from < dtos.size(); from += MAX_BATCH_SIZE) {
                List<PresenceDto> chunk = dtos.subList(from, Math.min(from + MAX_BATCH_SIZE, dtos.size()));
                hub.broadcastToTenant(tenantId, "/topic/presence", chunk);
            }
        }
    }
}
