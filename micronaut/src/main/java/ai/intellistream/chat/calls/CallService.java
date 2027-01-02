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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.CallEvent;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.scheduling.TaskExecutors;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * 1:1 WebRTC call signalling, authorisation, timeout teardown, and conversation archive notes,
 * routed strictly by tenant-scoped {@code userId} and verified against {@code tenantId}.
 */
@Singleton
public class CallService {

    private static final Logger log = LoggerFactory.getLogger(CallService.class);
    public static final String CALLS_USER_QUEUE = "/user/queue/calls";
    private static final int MAX_SIGNAL_CHARS = 16_384;

    private final CallRegistry registry;
    private final CallProperties properties;
    private final ConversationService conversations;
    private final UserService users;
    private final MarkdownRenderer markdown;
    private final WsHub wsHub;
    private final ExecutorService blockingExecutor;

    public CallService(CallRegistry registry,
                       CallProperties properties,
                       ConversationService conversations,
                       UserService users,
                       MarkdownRenderer markdown,
                       WsHub wsHub,
                       @Named(TaskExecutors.BLOCKING) ExecutorService blockingExecutor) {
        this.registry = registry;
        this.properties = properties;
        this.conversations = conversations;
        this.users = users;
        this.markdown = markdown;
        this.wsHub = wsHub;
        this.blockingExecutor = blockingExecutor;
    }

    @PostConstruct
    void registerDisconnectHook() {
        wsHub.setSessionClosedListener(client -> {
            String sid = client.sessionId();
            if (registry.isSessionInCall(sid)) {
                blockingExecutor.execute(() -> {
                    try {
                        endForSession(sid);
                    } catch (RuntimeException e) {
                        log.warn("Could not end calls for disconnected session {}", sid, e);
                    }
                });
            }
        });
    }

    public void invite(Long conversationId, User caller, @Nullable String callerSession, CallMedia media) {
        if (!properties.isConfigured()) {
            throw new CallsUnavailableException();
        }
        if (caller.id() == null || caller.tenantId() == null) {
            throw new CallsUnavailableException();
        }
        var conversation = conversations.requireById(conversationId);
        var callee = requireCallable(conversation, caller);

        Call call;
        try {
            call = registry.invite(caller.tenantId(), conversationId,
                    caller.id(), caller.username(),
                    callee.id(), callee.username(),
                    media, callerSession);
        } catch (CallBusyException e) {
            send(caller.id(), CallEvent.busy(e.getUsername(), displayName(
                    e.getUserId() == caller.id() ? caller : callee)));
            return;
        }

        send(callee.id(), CallEvent.invite(call, displayName(caller)));
        send(caller.id(), CallEvent.ringing(call, displayName(callee)));
    }

    public void accept(String callId, User callee, @Nullable String calleeSession) {
        if (callee.id() == null || callee.tenantId() == null) return;
        registry.accept(callee.tenantId(), callId, callee.id(), calleeSession).ifPresent(call -> {
            send(call.callerUserId(), CallEvent.accepted(call));
            send(call.calleeUserId(), CallEvent.accepted(call));
        });
    }

    public void hangUp(String callId, User actor, CallEndReason reason) {
        if (actor.id() == null || actor.tenantId() == null) return;
        registry.end(actor.tenantId(), callId, actor.id(), reason).ifPresent(this::finish);
    }

    public void signal(String callId, User from, String kind, @Nullable JsonNode payload) {
        if (payload == null || exceedsSize(payload, MAX_SIGNAL_CHARS)) {
            throw new IllegalArgumentException("Signal payload missing or too large");
        }
        if (from.id() == null || from.tenantId() == null) {
            throw new AccessDeniedException("Not a participant in this call");
        }
        var call = registry.find(from.tenantId(), callId).orElse(null);
        if (call == null) return;
        var peerUserId = call.peerUserIdOf(from.id());
        if (peerUserId == null) {
            throw new AccessDeniedException("Not a participant in this call");
        }
        send(peerUserId, CallEvent.signal(callId, from.username(), kind, payload));
    }

    private static boolean exceedsSize(JsonNode node, int maxChars) {
        return estimateChars(node, maxChars) > maxChars;
    }

    private static int estimateChars(@Nullable JsonNode node, int limit) {
        if (node == null || node.isNull()) return 4;
        if (node.isString()) return estimateJsonStringChars(node.getStringValue(), limit);
        if (node.isNumber() || node.isBoolean()) return 8;
        int total = 2;
        if (node.isArray()) {
            for (var child : node.values()) {
                total += estimateChars(child, limit - total) + 1;
                if (total > limit) return total;
            }
            return total;
        }
        if (node.isObject()) {
            for (var entry : node.entries()) {
                total += estimateJsonStringChars(entry.getKey(), limit - total) + 2;
                if (total > limit) return total;
                total += estimateChars(entry.getValue(), limit - total);
                if (total > limit) return total;
            }
            return total;
        }
        return 8;
    }

    private static int estimateJsonStringChars(String s, int limit) {
        int len = 2;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\' || c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t') {
                len += 2;
            } else if (c < 0x20) {
                len += 6;
            } else {
                len += 1;
            }
            if (len > limit) return len;
        }
        return len;
    }

    public void sweepTimeouts() {
        registry.expireRinging(properties.getRingTimeout()).forEach(this::finish);
    }

    public void endForSession(@Nullable String sessionId) {
        registry.endForSession(sessionId, CallEndReason.DISCONNECTED).forEach(this::finish);
    }

    @PreDestroy
    void endAllOnShutdown() {
        wsHub.setSessionClosedListener(null);
        var live = registry.live();
        if (live.isEmpty()) return;
        log.info("Ending {} live call(s) for shutdown", live.size());
        for (var call : live) {
            registry.end(call.id(), null, CallEndReason.DISCONNECTED).ifPresent(ended -> {
                send(ended.callerUserId(), CallEvent.ended(ended, CallEndReason.DISCONNECTED));
                send(ended.calleeUserId(), CallEvent.ended(ended, CallEndReason.DISCONNECTED));
            });
        }
    }

    private void finish(Call call) {
        CallEndReason reason = call.endReason() != null ? call.endReason() : CallEndReason.HANGUP;
        send(call.callerUserId(), CallEvent.ended(call, reason));
        send(call.calleeUserId(), CallEvent.ended(call, reason));
        try {
            archive(call);
        } catch (RuntimeException e) {
            log.warn("Could not write the archive line for call {}", call.id(), e);
        }
    }

    private void archive(Call call) {
        var conversation = conversations.requireById(call.conversationId());
        var author = users.requireById(call.callerUserId());
        var body = call.answeredAt() != null
                ? "_" + label(call.media()) + " · " + humanDuration(call.talkTime()) + "_"
                : "_Missed " + label(call.media()).toLowerCase(Locale.ROOT) + "_";

        var saved = conversations.post(conversation, author, body);
        var dto = ConversationMessageDto.from(saved, author,
                markdown.renderInConversation(call.tenantId(), saved.bodyMarkdown()),
                List.of(), List.of(), 0L, List.of());
        wsHub.broadcast("/topic/conversations/" + call.conversationId(), dto);
    }

    private static String label(CallMedia media) {
        return media == CallMedia.VIDEO ? "Video call" : "Call";
    }

    static String humanDuration(Duration d) {
        long seconds = Math.max(0, d.toSeconds());
        if (seconds < 60) return seconds + " sec";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + " min";
        return (minutes / 60) + " h " + String.format("%02d", minutes % 60) + " min";
    }

    private User requireCallable(Conversation conversation, User caller) {
        if (!caller.tenantId().equals(conversation.tenantId())) {
            throw new ResourceNotFoundException("Conversation not found: " + conversation.id());
        }
        conversations.requireMember(conversation, caller);
        if (conversation.type() != ConversationType.DIRECT) {
            throw new CallsUnavailableException();
        }
        var memberIds = conversations.members(conversation).stream()
                .map(ConversationMember::userId)
                .filter(uid -> !uid.equals(caller.id()))
                .toList();
        if (memberIds.isEmpty()) {
            throw new CallsUnavailableException();
        }
        var usersById = users.findByIdMap(memberIds);
        var peer = usersById.get(memberIds.getFirst());
        if (peer == null || peer.id() == null || !caller.tenantId().equals(peer.tenantId())) {
            throw new CallsUnavailableException();
        }
        return peer;
    }

    private void send(long userId, CallEvent event) {
        wsHub.sendToUser(userId, CALLS_USER_QUEUE, event);
    }

    private static String displayName(User user) {
        var name = user.displayName();
        return name == null || name.isBlank() ? user.username() : name;
    }

    public static class CallsUnavailableException extends RuntimeException {
        public CallsUnavailableException() {
            super("Calling is not available for this conversation");
        }
    }
}
