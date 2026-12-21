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

import io.micronaut.json.tree.JsonNode;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

/**
 * Compact JSON-over-WebSocket inbound wire envelope replacing STOMP framing.
 *
 * <p>Operations:
 * <ul>
 *   <li>{@code sub}: subscribe to {@code dest} (optional {@code id}, optional {@code ack: true}).</li>
 *   <li>{@code unsub}: unsubscribe by {@code dest} or {@code id}.</li>
 *   <li>{@code send}: dispatch application message to {@code /app/...} {@code dest} with JSON {@code body}.</li>
 *   <li>{@code ping}: heartbeat; server replies {@code {"op":"pong"}}.</li>
 *   <li>{@code hello}: update client idle duration ({@code idleMs}).</li>
 * </ul>
 */
@Serdeable
public record WsFrame(
        @Nullable String op,
        @Nullable String id,
        @Nullable String dest,
        @Nullable Boolean ack,
        @Nullable JsonNode body,
        @Nullable Long idleMs
) {}
