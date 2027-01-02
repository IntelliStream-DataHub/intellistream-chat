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

import io.micronaut.context.annotation.Requires;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.serde.annotation.Serdeable;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.regex.Pattern;

/**
 * Load-benchmark only ({@code @Requires(env = "bench")} — never registered in production).
 * Fans a message out to {@code /topic/channels/{roomId}} with zero DB, Markdown, or Lucene
 * overhead so the pure Netty WebSocket + {@link WsHub} zero-copy fan-out ceiling can be measured.
 */
@Singleton
@Requires(env = "bench")
public class BenchWsAppHandler implements WsAppHandler {

    private static final Pattern BENCH_ECHO = Pattern.compile("^/app/bench/(\\d+)/echo$");

    private final WsHub hub;

    public BenchWsAppHandler(WsHub hub) {
        this.hub = hub;
    }

    @Override
    public boolean supports(String destination) {
        return destination != null && BENCH_ECHO.matcher(destination).matches();
    }

    @Override
    public boolean isBlocking() {
        return false;
    }

    @Override
    public void handle(WsClient client, String destination, @Nullable JsonNode body) {
        var m = BENCH_ECHO.matcher(destination);
        if (!m.matches()) {
            return;
        }
        String roomId = m.group(1);
        String payload = "";
        if (body != null) {
            if (body.isString()) {
                payload = body.getStringValue();
            } else if (body.isObject() && body.get("bodyMarkdown") != null && body.get("bodyMarkdown").isString()) {
                payload = body.get("bodyMarkdown").getStringValue();
            } else {
                payload = body.toString();
            }
        }
        hub.broadcast("/topic/channels/" + roomId, new BenchBroadcast("bench", payload));
    }

    @Serdeable
    public record BenchBroadcast(String type, String bodyMarkdown) {}
}
