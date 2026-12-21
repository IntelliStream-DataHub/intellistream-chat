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
import org.jspecify.annotations.Nullable;

/**
 * Handler for inbound {@code op: "send"} WebSocket frames targeting an {@code /app/...} route.
 */
public interface WsAppHandler {

    /** True if this handler owns {@code destination}. */
    boolean supports(String destination);

    /**
     * True if {@link #handle} performs blocking I/O (DB/Lucene) and must be dispatched off the
     * Netty event loop onto virtual threads. Pure in-memory handlers (e.g. bench echo) return false.
     */
    default boolean isBlocking() {
        return true;
    }

    void handle(WsClient client, String destination, @Nullable JsonNode body);
}
