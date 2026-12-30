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

package ai.intellistream.chat.calls;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;

public record Call(String id,
                   Long conversationId,
                   String caller,
                   String callee,
                   CallMedia media,
                   CallState state,
                   @Nullable String callerSession,
                   @Nullable String calleeSession,
                   Instant ringingSince,
                   @Nullable Instant answeredAt,
                   @Nullable Instant endedAt,
                   @Nullable CallEndReason endReason) {

    static Call ringing(String id, Long conversationId, String caller, String callee,
                        CallMedia media, @Nullable String callerSession, Instant now) {
        return new Call(id, conversationId, caller, callee, media,
                CallState.RINGING, callerSession, null, now, null, null, null);
    }

    Call answered(@Nullable String calleeSession, Instant now) {
        return new Call(id, conversationId, caller, callee, media,
                CallState.ACTIVE, callerSession, calleeSession, ringingSince, now, null, null);
    }

    Call ended(CallEndReason reason, Instant now) {
        return new Call(id, conversationId, caller, callee, media,
                CallState.ENDED, callerSession, calleeSession, ringingSince, answeredAt, now, reason);
    }

    public @Nullable String peerOf(String username) {
        if (caller.equals(username)) return callee;
        if (callee.equals(username)) return caller;
        return null;
    }

    public boolean involves(String username) {
        return caller.equals(username) || callee.equals(username);
    }

    public boolean usesSession(@Nullable String sessionId) {
        return sessionId != null
                && (sessionId.equals(callerSession) || sessionId.equals(calleeSession));
    }

    public Duration talkTime() {
        if (answeredAt == null || endedAt == null) return Duration.ZERO;
        return Duration.between(answeredAt, endedAt);
    }
}
