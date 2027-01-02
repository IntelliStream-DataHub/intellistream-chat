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

import ai.intellistream.chat.calls.CallEndReason;
import ai.intellistream.chat.calls.CallMedia;
import ai.intellistream.chat.calls.CallService;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.web.dto.CallEvent;
import io.micronaut.json.tree.JsonNode;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Set;

/**
 * WebSocket handler for {@code /app/calls/**} signalling frames (invite, accept, decline, hangup, signal).
 */
@Singleton
public class CallWsAppHandler implements WsAppHandler {

    private static final String PREFIX = "/app/calls/";
    private static final Set<String> VALID_SIGNAL_KINDS = Set.of("offer", "answer", "candidate");

    private final CallService calls;
    private final RateLimiter rateLimiter;
    private final WsHub wsHub;

    public CallWsAppHandler(CallService calls,
                            RateLimiter rateLimiter,
                            WsHub wsHub) {
        this.calls = calls;
        this.rateLimiter = rateLimiter;
        this.wsHub = wsHub;
    }

    @Override
    public boolean supports(String destination) {
        return destination != null && destination.startsWith(PREFIX);
    }

    @Override
    public void handle(WsClient client, String destination, @Nullable JsonNode body) {
        User user = client.user();

        String tail = destination.substring(PREFIX.length());
        if ("invite".equals(tail)) {
            handleInvite(client, user, body);
            return;
        }
        int slash = tail.indexOf('/');
        if (slash <= 0 || slash == tail.length() - 1) {
            throw new IllegalArgumentException("Unknown call destination: " + destination);
        }
        String callId = tail.substring(0, slash);
        String action = tail.substring(slash + 1);
        switch (action) {
            case "accept" -> {
                guardControlRate(user.username());
                calls.accept(callId, user, client.sessionId());
            }
            case "decline" -> {
                guardControlRate(user.username());
                calls.hangUp(callId, user, CallEndReason.DECLINED);
            }
            case "hangup" -> {
                guardControlRate(user.username());
                calls.hangUp(callId, user, CallEndReason.HANGUP);
            }
            case "signal" -> {
                if (!rateLimiter.tryAcquire(user.username(), "call-signal", 600, Duration.ofMinutes(1))) {
                    throw new RateLimitExceededException("call signalling rate exceeded");
                }
                if (body == null || !body.isObject()) {
                    throw new IllegalArgumentException("Signal body required");
                }
                JsonNode kindNode = body.get("kind");
                String kind = kindNode != null && kindNode.isString() ? kindNode.getStringValue() : null;
                if (kind == null || !VALID_SIGNAL_KINDS.contains(kind)) {
                    throw new IllegalArgumentException("Invalid signal kind");
                }
                JsonNode payload = body.get("payload");
                calls.signal(callId, user, kind, payload);
            }
            default -> throw new IllegalArgumentException("Unknown call action: " + action);
        }
    }

    private void handleInvite(WsClient client, ai.intellistream.chat.domain.User user, @Nullable JsonNode body) {
        if (!rateLimiter.tryAcquire(user.username(), "call-invite", 10, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("call rate exceeded");
        }
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Invite payload required");
        }
        Long conversationId = parseLong(body.get("conversationId"));
        JsonNode mediaNode = body.get("media");
        if (conversationId == null || mediaNode == null || !mediaNode.isString()) {
            throw new IllegalArgumentException("conversationId and media are required");
        }
        CallMedia media;
        try {
            media = CallMedia.valueOf(mediaNode.getStringValue().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid call media");
        }
        try {
            calls.invite(conversationId, user, client.sessionId(), media);
        } catch (CallService.CallsUnavailableException e) {
            wsHub.sendToUser(user.id(), CallService.CALLS_USER_QUEUE, CallEvent.failed("UNAVAILABLE"));
        }
    }

    private void guardControlRate(String username) {
        if (!rateLimiter.tryAcquire(username, "call-control", 120, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("call control rate exceeded");
        }
    }

    private static @Nullable Long parseLong(@Nullable JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isNumber()) return node.getLongValue();
        if (node.isString()) {
            try {
                return Long.parseLong(node.getStringValue().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
