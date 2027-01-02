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
 * Coalesces {@code /topic/presence} updates over a 500ms window and emits them in JSON array
 * batches of up to {@link #MAX_BATCH_SIZE} (200) DTOs per frame (matching Spring's
 * {@code PresenceBroadcaster} and {@code static/js/presence.js}), preventing quadratic fan-out
 * during reconnect storms.
 *
 * <p>Queues usernames and computes fresh {@link PresenceDto} snapshots at flush time so an
 * out-of-order disconnect task can never overwrite a fresher reconnect state.
 */
@Singleton
public class PresenceBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(PresenceBroadcaster.class);
    public static final int MAX_BATCH_SIZE = 200;

    private final WsHub hub;
    private final PresenceService presenceService;
    private final Set<String> pendingUsernames = ConcurrentHashMap.newKeySet();

    public PresenceBroadcaster(WsHub hub, PresenceService presenceService) {
        this.hub = hub;
        this.presenceService = presenceService;
    }

    /** Enqueue {@code username} to have its current presence state flushed in the next 500ms batch. */
    public void publish(String username) {
        if (username == null || username.isBlank()) return;
        pendingUsernames.add(username);
    }

    /** Convenience overload accepting a DTO; still refreshes state at flush time to avoid stale races. */
    public void publish(PresenceDto dto) {
        if (dto != null) {
            publish(dto.username());
        }
    }

    @Scheduled(fixedDelay = "500ms")
    public void flush() {
        if (pendingUsernames.isEmpty()) {
            return;
        }
        List<String> drained = new ArrayList<>();
        var it = pendingUsernames.iterator();
        while (it.hasNext()) {
            String u = it.next();
            it.remove();
            drained.add(u);
        }
        if (drained.isEmpty()) {
            return;
        }
        List<PresenceDto> dtos;
        try {
            dtos = presenceService.presenceFor(drained);
        } catch (RuntimeException ex) {
            // Re-queue on transient DB failure so offline/online transitions are never lost
            pendingUsernames.addAll(drained);
            log.warn("Presence flush failed for {} user(s); re-queued for next window: {}",
                    drained.size(), ex.getMessage());
            return;
        }
        for (int from = 0; from < dtos.size(); from += MAX_BATCH_SIZE) {
            List<PresenceDto> chunk = dtos.subList(from, Math.min(from + MAX_BATCH_SIZE, dtos.size()));
            hub.broadcast("/topic/presence", chunk);
        }
    }
}
