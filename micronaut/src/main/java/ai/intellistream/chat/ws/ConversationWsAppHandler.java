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

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.TypingEvent;
import io.micronaut.json.tree.JsonNode;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Real-time WebSocket handler for {@code /app/conversations/{id}/send} and
 * {@code /app/conversations/{id}/typing}.
 */
@Singleton
public class ConversationWsAppHandler implements WsAppHandler {

    private static final Pattern SEND_DEST = Pattern.compile("^/app/conversations/(\\d+)/send$");
    private static final Pattern TYPING_DEST = Pattern.compile("^/app/conversations/(\\d+)/typing$");

    private final ConversationService conversations;
    private final MarkdownRenderer markdown;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;
    private final ConversationAlertPublisher alerts;
    private final ChannelExtrasHook extras;

    public ConversationWsAppHandler(ConversationService conversations,
                                    MarkdownRenderer markdown,
                                    WsHub wsHub,
                                    RateLimiter rateLimiter,
                                    ConversationAlertPublisher alerts,
                                    @Nullable ChannelExtrasHook extras) {
        this.conversations = conversations;
        this.markdown = markdown;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
        this.alerts = alerts;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
    }

    @Override
    public boolean supports(String destination) {
        return destination != null
                && (SEND_DEST.matcher(destination).matches() || TYPING_DEST.matcher(destination).matches());
    }

    @Override
    public void handle(WsClient client, String destination, @Nullable JsonNode body) {
        var sendMatcher = SEND_DEST.matcher(destination);
        if (sendMatcher.matches()) {
            long conversationId = parseId(sendMatcher.group(1));
            handleSend(client, conversationId, body);
            return;
        }
        var typingMatcher = TYPING_DEST.matcher(destination);
        if (typingMatcher.matches()) {
            long conversationId = parseId(typingMatcher.group(1));
            handleTyping(client, conversationId);
        }
    }

    private void handleSend(WsClient client, long conversationId, @Nullable JsonNode body) {
        User user = client.user();
        if (!rateLimiter.tryAcquire(user.rateLimitKey(), "ws-conv-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("send rate exceeded");
        }
        String text = ChatWsAppHandler.extractString(body, "body");
        var conversation = conversations.requireByIdCached(conversationId);
        if (!Long.valueOf(client.tenantId()).equals(conversation.tenantId())) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        var saved = conversations.post(conversation, user, text);
        var dto = ConversationMessageDto.from(saved, user,
                markdown.renderInConversation(client.tenantId(), saved.bodyMarkdown()));
        wsHub.broadcast("/topic/conversations/" + conversationId, dto);
        extras.unfurlConversationMessage(client.tenantId(), dto);
        alerts.alert(conversation, saved, user);
    }

    private void handleTyping(WsClient client, long conversationId) {
        User user = client.user();
        if (!rateLimiter.tryAcquire(user.rateLimitKey(), "ws-conv-typing", 60, Duration.ofMinutes(1))) {
            return;
        }
        var conversation = conversations.requireByIdCached(conversationId);
        if (!Long.valueOf(client.tenantId()).equals(conversation.tenantId())) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        conversations.requireMemberCached(conversation, user);
        wsHub.broadcast("/topic/conversations/" + conversationId + "/typing",
                new TypingEvent(user.username(), user.displayName()));
    }

    private static long parseId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid conversation id");
        }
    }
}
