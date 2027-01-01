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

import io.micronaut.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for zero-allocation WS destination parsing and alert JSON wire shape. */
class WsPerfUnitsTest {

    @Test
    void chatWsAppHandlerParsesChannelIdsWithoutRegexAndRejectsInvalidForms() {
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/42/send", "/send")).isEqualTo(42L);
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/0/typing", "/typing")).isZero();
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/" + Long.MAX_VALUE + "/send", "/send"))
                .isEqualTo(Long.MAX_VALUE);

        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/99999999999999999999/send", "/send")).isEqualTo(-1L);
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/9223372036854775808/send", "/send")).isEqualTo(-1L);
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/-1/send", "/send")).isEqualTo(-1L);
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels//send", "/send")).isEqualTo(-1L);
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/12a/send", "/send")).isEqualTo(-1L);
        assertThat(ChatWsAppHandler.parseChannelId("/app/channels/42/typing", "/send")).isEqualTo(-1L);
        assertThat(ChatWsAppHandler.parseChannelId(null, "/send")).isEqualTo(-1L);
    }

    @Test
    void wsHubEventWireFrameFormatMatchesExtractEventFrameContract() {
        String wire = WsHub.buildEventWireFrame("/topic/channels/42", "{\"type\":\"created\",\"id\":\"7\"}");
        assertThat(wire)
                .startsWith("{\"op\":\"event\",\"dest\":\"/topic/channels/42\",\"body\":")
                .endsWith("{\"type\":\"created\",\"id\":\"7\"}}");
    }

    @Test
    void channelMessageAlertOmitsNullParentIdAndIncludesNonNullParentId() throws Exception {
        JsonMapper mapper = JsonMapper.createDefault();
        var topLevel = new ChannelAlertPublisher.ChannelMessageAlert(
                "created", 5L, 100L, null, "alice", "Alice", "hello", List.of("bob"), List.of());
        String topJson = mapper.writeValueAsString(topLevel);
        assertThat(topJson)
                .contains("\"type\":\"created\"")
                .contains("\"authorUsername\":\"alice\"")
                .doesNotContain("\"parentId\"");

        var reply = new ChannelAlertPublisher.ChannelMessageAlert(
                "created", 5L, 101L, 100L, "bob", "Bob", "reply", List.of(), List.of("alice"));
        String replyJson = mapper.writeValueAsString(reply);
        assertThat(replyJson)
                .contains("\"parentId\"")
                .contains("\"threadParticipants\":[\"alice\"]");
    }
}
