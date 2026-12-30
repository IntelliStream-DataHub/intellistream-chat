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

package ai.intellistream.chat.web.dto;

import ai.intellistream.chat.calls.Call;
import ai.intellistream.chat.calls.CallEndReason;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CallEvent(String type,
                        @Nullable String callId,
                        @Nullable Long conversationId,
                        @Nullable String peer,
                        @Nullable String peerDisplayName,
                        @Nullable String media,
                        @Nullable Boolean polite,
                        @Nullable String reason,
                        @Nullable String signalKind,
                        @Nullable JsonNode payload) {

    public static CallEvent invite(Call call, String callerDisplayName) {
        return new CallEvent("invite", call.id(), call.conversationId(),
                call.caller(), callerDisplayName, call.media().name(),
                true, null, null, null);
    }

    public static CallEvent ringing(Call call, String calleeDisplayName) {
        return new CallEvent("ringing", call.id(), call.conversationId(),
                call.callee(), calleeDisplayName, call.media().name(),
                false, null, null, null);
    }

    public static CallEvent accepted(Call call) {
        return new CallEvent("accepted", call.id(), call.conversationId(),
                null, null, call.media().name(), null, null, null, null);
    }

    public static CallEvent ended(Call call, CallEndReason reason) {
        return new CallEvent("ended", call.id(), call.conversationId(),
                null, null, null, null, reason.name(), null, null);
    }

    public static CallEvent busy(String peer, String peerDisplayName) {
        return new CallEvent("busy", null, null, peer, peerDisplayName,
                null, null, null, null, null);
    }

    public static CallEvent signal(String callId, String from, String kind, JsonNode payload) {
        return new CallEvent("signal", callId, null, from, null, null, null, null, kind, payload);
    }

    public static CallEvent failed(String reason) {
        return new CallEvent("failed", null, null, null, null, null, null, reason, null, null);
    }
}
