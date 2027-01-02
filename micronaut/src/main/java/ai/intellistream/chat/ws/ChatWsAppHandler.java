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
import ai.intellistream.chat.metrics.WritePathMetrics;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.Durability;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.web.dto.TypingEvent;
import io.micronaut.json.tree.JsonNode;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Real-time WebSocket handler for {@code /app/channels/{id}/send} and
 * {@code /app/channels/{id}/typing}.
 */
@Singleton
public class ChatWsAppHandler implements WsAppHandler {

    private static final String CHANNEL_PREFIX = "/app/channels/";
    private static final String SEND_SUFFIX = "/send";
    private static final String TYPING_SUFFIX = "/typing";

    private final ChannelService channelService;
    private final MessageService messageService;
    private final MarkdownRenderer markdown;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;
    private final MentionService mentionService;
    private final ChannelAlertPublisher channelAlerts;
    private final ChannelExtrasHook extras;
    private final @Nullable WritePathMetrics metrics;

    public ChatWsAppHandler(ChannelService channelService,
                            MessageService messageService,
                            MarkdownRenderer markdown,
                            WsHub wsHub,
                            RateLimiter rateLimiter,
                            MentionService mentionService,
                            ChannelAlertPublisher channelAlerts,
                            @Nullable ChannelExtrasHook extras,
                            @Nullable WritePathMetrics metrics) {
        this.channelService = channelService;
        this.messageService = messageService;
        this.markdown = markdown;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
        this.mentionService = mentionService;
        this.channelAlerts = channelAlerts;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
        this.metrics = metrics;
    }

    @Override
    public boolean supports(String destination) {
        return parseChannelId(destination, SEND_SUFFIX) >= 0
                || parseChannelId(destination, TYPING_SUFFIX) >= 0;
    }

    @Override
    public void handle(WsClient client, String destination, @Nullable JsonNode body) {
        long sendChannelId = parseChannelId(destination, SEND_SUFFIX);
        if (sendChannelId >= 0) {
            handleSend(client, sendChannelId, body);
            return;
        }
        long typingChannelId = parseChannelId(destination, TYPING_SUFFIX);
        if (typingChannelId >= 0) {
            handleTyping(client, typingChannelId);
        }
    }

    private void handleSend(WsClient client, long channelId, @Nullable JsonNode body) {
        var lap = metrics != null ? metrics.lap() : null;
        User user = client.user();
        long tenantId = client.tenantId();
        long authorId = client.userId();
        if (lap != null) lap.mark(metrics.resolveUser);
        if (!rateLimiter.tryAcquire(user.rateLimitKey(), "ws-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("send rate exceeded");
        }
        String text = extractString(body, "body");
        String clientId = extractString(body, "clientId");
        if (clientId != null && clientId.length() > 64) {
            clientId = clientId.substring(0, 64);
        }
        if (text == null || text.isBlank()) {
            sendNotice(client, text, clientId, "error", "Message body cannot be empty");
            return;
        }
        if (text.length() > 8000) {
            sendNotice(client, text, clientId, "error", "Message body too long (max 8000 chars)");
            return;
        }

        var channel = channelService.requireByIdForMessaging(channelId);
        if (!Long.valueOf(tenantId).equals(channel.tenantId())) {
            throw new ResourceNotFoundException("Channel not found: " + channelId);
        }
        if (lap != null) lap.mark(metrics.loadChannel);
        ChannelExtrasHook.SlashResult slashed;
        try {
            slashed = extras.dispatchSlash(channel, user, text);
        } catch (IllegalArgumentException badArgs) {
            sendNotice(client, text, clientId, "error", badArgs.getMessage());
            return;
        }
        if (lap != null) lap.mark(metrics.slashDispatch);
        if (slashed.notice() != null) {
            sendNotice(client, text, clientId, slashed.notice().level(), slashed.notice().text());
        }
        if (slashed.handled()) {
            var saved = slashed.message();
            if (saved == null) {
                if (lap != null) lap.finish(metrics.total);
                return;
            }
            var mentions = mentionService.usernamesForMessage(saved.id());
            if (lap != null) lap.mark(metrics.mentionReadback);
            var poll = extras.pollFor(saved.id(), user);
            if (lap != null) lap.mark(metrics.pollLookup);
            var knownMentions = mentions.isEmpty() ? Set.<String>of()
                    : mentions.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
            var bodyHtml = markdown.render(saved.bodyMarkdown(), knownMentions);
            if (lap != null) lap.mark(metrics.render);
            var dto = MessageDto.from(saved, user, bodyHtml, List.of(), List.of(), 0L, mentions, poll, null);
            String finalClientId = clientId;
            Durability.alreadyCommitted().whenDurable(() -> {
                wsHub.broadcast("/topic/channels/" + channelId, MessageEvent.created(dto, finalClientId));
                channelAlerts.alertMessage(tenantId, authorId, dto);
                extras.unfurlChannelMessage(tenantId, dto);
            });
            if (lap != null) {
                lap.mark(metrics.broadcast);
                lap.finish(metrics.total);
            }
            return;
        }

        // Pre-render Markdown BEFORE writeBehind.enqueue() when body contains no '@' so the
        // broadcast action is already attached when the batcher commits (preserves strict order).
        String finalClientId = clientId;
        if (text.indexOf('@') < 0) {
            String trimmed = text.trim();
            String bodyHtml = markdown.render(trimmed, Set.of());
            if (lap != null) lap.mark(metrics.render);
            var posted = messageService.postBuffered(channel, user, text, msg -> {
                var dto = MessageDto.from(msg, user, bodyHtml, List.of(), List.of(), 0L, List.of(), null, null);
                return () -> {
                    wsHub.broadcast("/topic/channels/" + channelId, MessageEvent.created(dto, finalClientId));
                    channelAlerts.alertMessage(tenantId, authorId, dto);
                    extras.unfurlChannelMessage(tenantId, dto);
                };
            });
            if (lap != null) {
                lap.mark(metrics.persist);
                lap.finish(metrics.total);
            }
            posted.whenFailed(() -> sendNotice(client, text, finalClientId, "error",
                    "Message could not be saved. Please try again."));
            return;
        }

        var posted = messageService.postBuffered(channel, user, text);
        if (lap != null) lap.mark(metrics.persist);
        var saved = posted.message();
        var mentions = posted.mentionedUsernames();
        var knownMentions = mentions.isEmpty() ? Set.<String>of()
                : mentions.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        var bodyHtml = markdown.render(saved.bodyMarkdown(), knownMentions);
        if (lap != null) lap.mark(metrics.render);
        var dto = MessageDto.from(saved, user, bodyHtml, List.of(), List.of(), 0L, mentions, null, null);
        posted.whenDurable(() -> {
            wsHub.broadcast("/topic/channels/" + channelId, MessageEvent.created(dto, finalClientId));
            channelAlerts.alertMessage(tenantId, authorId, dto);
            extras.unfurlChannelMessage(tenantId, dto);
        });
        if (lap != null) {
            lap.mark(metrics.broadcast);
            lap.finish(metrics.total);
        }
        posted.whenFailed(() -> sendNotice(client, text, finalClientId, "error",
                "Message could not be saved. Please try again."));
    }

    private void handleTyping(WsClient client, long channelId) {
        User user = client.user();
        if (!rateLimiter.tryAcquire(user.rateLimitKey(), "ws-typing", 60, Duration.ofMinutes(1))) {
            return;
        }
        var channel = channelService.requireByIdForMessaging(channelId);
        if (!Long.valueOf(client.tenantId()).equals(channel.tenantId())) {
            throw new ResourceNotFoundException("Channel not found: " + channelId);
        }
        channelService.requireWriteAccessCached(channel, user);
        wsHub.broadcast("/topic/channels/" + channelId + "/typing",
                new TypingEvent(user.username(), user.displayName()));
    }

    private void sendNotice(WsClient client, @Nullable String body, @Nullable String clientId,
                            @Nullable String level, @Nullable String text) {
        wsHub.sendToUser(client.userId(), "/user/queue/notices",
                Map.of(
                        "level", level == null ? "error" : level,
                        "text", text == null ? "" : text,
                        "body", body == null ? "" : body,
                        "clientId", clientId == null ? "" : clientId));
    }

    static @Nullable String extractString(@Nullable JsonNode body, String field) {
        if (body == null || !body.isObject()) return null;
        var node = body.get(field);
        return node != null && node.isString() ? node.getStringValue() : null;
    }

    /** Zero-allocation parser for {@code /app/channels/<non-negative-digits><suffix>}; returns -1 if unmatched. */
    static long parseChannelId(@Nullable String destination, String suffix) {
        if (destination == null
                || !destination.startsWith(CHANNEL_PREFIX)
                || !destination.endsWith(suffix)) {
            return -1L;
        }
        int start = CHANNEL_PREFIX.length();
        int end = destination.length() - suffix.length();
        if (start >= end || end - start > 19) {
            return -1L;
        }
        long value = 0L;
        for (int i = start; i < end; i++) {
            char c = destination.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
            int digit = c - '0';
            if (value > (Long.MAX_VALUE - digit) / 10L) {
                return -1L;
            }
            value = value * 10L + digit;
        }
        return value;
    }
}
