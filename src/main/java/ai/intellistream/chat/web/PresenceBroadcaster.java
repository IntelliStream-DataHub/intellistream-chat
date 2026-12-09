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

package ai.intellistream.chat.web;

import ai.intellistream.chat.web.dto.PresenceDto;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coalesces {@code /topic/presence} broadcasts over a short window (default 500 ms) so reconnect
 * waves and {@link PresenceAwaySweeper} bursts emit one batched frame instead of N separate
 * broadcasts to every connected socket.
 *
 * <p>Single-entry flushes emit a plain {@link PresenceDto} JSON object (matching the legacy wire
 * shape); multi-entry flushes emit a JSON array of up to {@value #MAX_BATCH} {@link PresenceDto}s
 * so no frame approaches the WebSocket message size cap. {@code presence.js} accepts both shapes.
 * Multiple updates for the same username inside a window collapse to the latest state.
 */
@Component
public class PresenceBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(PresenceBroadcaster.class);
    static final String TOPIC = "/topic/presence";
    static final int MAX_BATCH = 200;

    private final SimpMessagingTemplate broker;
    private final long coalesceMs;
    private final ConcurrentHashMap<String, PresenceDto> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler;

    @Autowired
    public PresenceBroadcaster(SimpMessagingTemplate broker,
                               @Value("${ichat.presence.coalesce-ms:500}") long coalesceMs) {
        this.broker = broker;
        this.coalesceMs = Math.max(0L, coalesceMs);
        this.scheduler = this.coalesceMs > 0
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "presence-coalesce");
                    t.setDaemon(true);
                    return t;
                })
                : null;
    }

    /** Immediate-mode factory for unit tests and legacy fallback constructors. */
    public static PresenceBroadcaster immediate(SimpMessagingTemplate broker) {
        return new PresenceBroadcaster(broker, 0L);
    }

    public void publish(PresenceDto dto) {
        if (dto == null || dto.username() == null) return;
        if (coalesceMs <= 0L) {
            broker.convertAndSend(TOPIC, dto);
            return;
        }
        pending.put(dto.username(), dto);
        scheduleFlush();
    }

    public void publishAll(Collection<PresenceDto> dtos) {
        if (dtos == null || dtos.isEmpty()) return;
        if (coalesceMs <= 0L) {
            for (var dto : dtos) {
                if (dto != null && dto.username() != null) {
                    broker.convertAndSend(TOPIC, dto);
                }
            }
            return;
        }
        boolean any = false;
        for (var dto : dtos) {
            if (dto != null && dto.username() != null) {
                pending.put(dto.username(), dto);
                any = true;
            }
        }
        if (any) {
            scheduleFlush();
        }
    }

    private void scheduleFlush() {
        if (scheduler != null && flushScheduled.compareAndSet(false, true)) {
            try {
                scheduler.schedule(this::flush, coalesceMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException ex) {
                flushScheduled.set(false);
            }
        }
    }

    /** Drain all pending presence updates and publish them in bounded batches. */
    void flush() {
        flushScheduled.set(false);
        try {
            var batch = new ArrayList<PresenceDto>(Math.min(MAX_BATCH, Math.max(16, pending.size())));
            for (var key : pending.keySet()) {
                var dto = pending.remove(key);
                if (dto != null) {
                    batch.add(dto);
                }
            }
            if (batch.isEmpty()) {
                return;
            }
            if (batch.size() == 1) {
                broker.convertAndSend(TOPIC, batch.get(0));
            } else {
                for (int from = 0; from < batch.size(); from += MAX_BATCH) {
                    var chunk = batch.subList(from, Math.min(from + MAX_BATCH, batch.size()));
                    broker.convertAndSend(TOPIC, chunk.size() == 1 ? chunk.get(0) : chunk);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to flush coalesced presence updates", ex);
        } finally {
            if (!pending.isEmpty()) {
                scheduleFlush();
            }
        }
    }

    @PreDestroy
    void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
