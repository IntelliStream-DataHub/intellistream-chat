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

package ai.intellistream.chat.web;

import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageForwardService;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.ForwardMessageRequest;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.ConversationAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@Controller("/api/messages")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class MessageForwardRestController {

    private final MessageForwardService forwards;
    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final MarkdownRenderer markdown;
    private final CurrentUser currentUser;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;
    private final ConversationAlertPublisher conversationAlerts;
    private final ChannelAlertPublisher channelAlerts;
    private final ChannelExtrasHook extras;

    public MessageForwardRestController(MessageForwardService forwards,
                                        ChannelService channelService,
                                        ConversationService conversationService,
                                        MarkdownRenderer markdown,
                                        CurrentUser currentUser,
                                        WsHub wsHub,
                                        RateLimiter rateLimiter,
                                        ConversationAlertPublisher conversationAlerts,
                                        ChannelAlertPublisher channelAlerts,
                                        @Nullable ChannelExtrasHook extras) {
        this.forwards = forwards;
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.markdown = markdown;
        this.currentUser = currentUser;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
        this.conversationAlerts = conversationAlerts;
        this.channelAlerts = channelAlerts;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
    }

    @Post("/{id}/forward")
    public Map<String, Object> forward(@PathVariable Long id,
                                       @Body @Valid ForwardMessageRequest body,
                                       Authentication auth,
                                       TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "http-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("forward rate exceeded");
        }
        boolean toChannel = body.channelId() != null;
        boolean toConversation = body.conversationId() != null;
        if (toChannel == toConversation) {
            throw new PublicBadRequestException(
                    "Forward to exactly one destination: a channel or a conversation.");
        }

        if (toChannel) {
            var target = channelService.requireById(me.tenantId(), body.channelId());
            var posted = forwards.forwardToChannel(id, target, body.comment(),
                    body.acknowledgeDisclosure(), me);
            var saved = posted.message();
            var dto = MessageDto.from(saved, me, markdown.render(me.tenantId(), saved.bodyMarkdown()),
                    List.of(), List.of(), 0L, posted.mentionedUsernames(), null, null);
            posted.whenDurable(() -> {
                wsHub.broadcast("/topic/channels/" + target.id(), MessageEvent.created(dto));
                channelAlerts.alertMessage(me.tenantId(), me.id(), dto);
                extras.unfurlChannelMessage(me.tenantId(), dto);
            });
            return Map.of("kind", "channel", "channelId", target.id(), "message", dto);
        }

        var target = conversationService.requireById(me.tenantId(), body.conversationId());
        var saved = forwards.forwardToConversation(id, target, body.comment(),
                body.acknowledgeDisclosure(), me);
        var dto = ConversationMessageDto.from(saved, me,
                markdown.renderInConversation(me.tenantId(), saved.bodyMarkdown()));
        wsHub.broadcast("/topic/conversations/" + target.id(), dto);
        extras.unfurlConversationMessage(me.tenantId(), dto);
        conversationAlerts.alert(target, saved, me);
        return Map.of("kind", "conversation", "conversationId", target.id(), "message", dto);
    }
}
