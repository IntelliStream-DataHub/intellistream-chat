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

import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AttachmentHook;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.EditMessageRequest;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.web.dto.ReactionRequest;
import ai.intellistream.chat.web.dto.SendMessageRequest;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Patch;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

@Controller("/api/messages")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class MessageRestController {

    private final MessageService messageService;
    private final ChannelService channelService;
    private final ReactionService reactionService;
    private final UserService userService;
    private final MarkdownRenderer markdown;
    private final CurrentUser currentUser;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;
    private final ChannelAlertPublisher channelAlerts;
    private final AttachmentHook attachmentHook;
    private final ChannelExtrasHook extras;

    public MessageRestController(MessageService messageService,
                                 ChannelService channelService,
                                 ReactionService reactionService,
                                 UserService userService,
                                 MarkdownRenderer markdown,
                                 CurrentUser currentUser,
                                 WsHub wsHub,
                                 RateLimiter rateLimiter,
                                 ChannelAlertPublisher channelAlerts,
                                 @Nullable AttachmentHook attachmentHook,
                                 @Nullable ChannelExtrasHook extras) {
        this.messageService = messageService;
        this.channelService = channelService;
        this.reactionService = reactionService;
        this.userService = userService;
        this.markdown = markdown;
        this.currentUser = currentUser;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
        this.channelAlerts = channelAlerts;
        this.attachmentHook = attachmentHook != null ? attachmentHook : AttachmentHook.NOOP;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
    }

    @Post("/{id}/reactions")
    public MessageDto addReaction(@PathVariable Long id,
                                  @Body @Valid ReactionRequest body,
                                  Authentication auth,
                                  TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "reaction-toggle", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("reaction rate exceeded");
        }
        var message = reactionService.addReaction(id, me, body.emoji());
        return broadcastUpdate(message, me);
    }

    @Delete("/{id}/reactions/{emoji}")
    public HttpResponse<Void> removeReaction(@PathVariable Long id,
                                             @PathVariable String emoji,
                                             Authentication auth,
                                             TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "reaction-toggle", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("reaction rate exceeded");
        }
        var message = reactionService.removeReaction(id, me, emoji);
        broadcastUpdate(message, me);
        return HttpResponse.noContent();
    }

    @Post("/{id}/pin")
    public MessageDto pin(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "msg-pin", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("pin rate exceeded");
        }
        return broadcastUpdate(messageService.pin(id, me), me);
    }

    @Delete("/{id}/pin")
    public MessageDto unpin(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "msg-pin", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("pin rate exceeded");
        }
        return broadcastUpdate(messageService.unpin(id, me), me);
    }

    @Patch("/{id}")
    public MessageDto edit(@PathVariable Long id,
                           @Body @Valid EditMessageRequest body,
                           Authentication auth,
                           TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "msg-edit", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("edit rate exceeded");
        }
        var pollEdit = extras.parseEditedPollCommand(body.body());
        if (pollEdit != null) {
            var updated = messageService.editWithHook(id, me, pollEdit.hostBody(),
                    msg -> extras.updatePoll(msg, pollEdit.question(), pollEdit.options()));
            return broadcastUpdate(updated, me);
        }
        var updated = messageService.edit(id, me, body.body());
        var dto = broadcastUpdate(updated, me);
        if (dto.linkPreview() == null) {
            extras.unfurlChannelMessage(me.tenantId(), dto);
        }
        return dto;
    }

    @Delete("/{id}")
    public HttpResponse<Void> delete(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "msg-delete", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("delete rate exceeded");
        }
        var deleted = messageService.delete(id, me);
        wsHub.broadcast("/topic/channels/" + deleted.channelId(),
                MessageEvent.deleted(deleted.id(), deleted.channelId(), deleted.parentId()));
        return HttpResponse.noContent();
    }

    @Get("/{id}/thread")
    public ThreadDto thread(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var parent = messageService.requireById(id);
        if (!java.util.Objects.equals(parent.tenantId(), me.tenantId())) {
            throw new ResourceNotFoundException("Message not found: " + id);
        }
        var channel = channelService.requireById(me.tenantId(), parent.channelId());
        channelService.requireMember(channel, me);
        var replies = messageService.threadRepliesFor(parent);

        var all = new ArrayList<Message>(1 + replies.size());
        all.add(parent);
        all.addAll(replies);
        var msgIds = all.stream().map(Message::id).toList();
        var authorIds = new HashSet<Long>();
        for (var m : all) authorIds.add(m.authorId());
        var usersById = userService.findByIdMapInTenant(me.tenantId(), authorIds);
        var parentAuthor = usersById.get(parent.authorId());
        if (parentAuthor == null) {
            throw new ResourceNotFoundException("Message not found: " + id);
        }
        var attachmentMap = attachmentHook.findForChannelMessages(msgIds);
        var reactionMap = reactionService.groupingsFor(msgIds, me);
        var knownMentions = markdown.resolveMentionUsernames(me.tenantId(),
                all.stream().map(Message::bodyMarkdown).toList());

        var dtos = new ArrayList<MessageDto>(1 + replies.size());
        dtos.add(MessageDto.from(
                parent,
                parentAuthor,
                markdown.render(parent.bodyMarkdown(), knownMentions),
                attachmentMap.getOrDefault(parent.id(), List.of()),
                reactionMap.getOrDefault(parent.id(), List.of()),
                replies.size(),
                List.of(), null, null));
        for (var reply : replies) {
            var replyAuthor = usersById.get(reply.authorId());
            if (replyAuthor == null) continue;
            dtos.add(MessageDto.from(
                    reply,
                    replyAuthor,
                    markdown.render(reply.bodyMarkdown(), knownMentions),
                    attachmentMap.getOrDefault(reply.id(), List.of()),
                    reactionMap.getOrDefault(reply.id(), List.of()),
                    0L,
                    List.of(), null, null));
        }
        var decorated = extras.decorateChannelMessages(me.tenantId(), dtos);
        if (decorated.isEmpty() || !parent.id().equals(decorated.getFirst().id())) {
            throw new ResourceNotFoundException("Message not found: " + id);
        }
        return new ThreadDto(decorated.getFirst(), decorated.subList(1, decorated.size()));
    }

    @Post("/{id}/replies")
    public MessageDto reply(@PathVariable Long id,
                            @Body @Valid SendMessageRequest body,
                            Authentication auth,
                            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "http-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("reply rate exceeded");
        }
        var saved = messageService.replyInThread(id, me, body.body());
        var parent = messageService.requireById(saved.parentId());
        var participants = messageService.threadParticipants(parent, me);
        var dto = MessageDto.from(saved, me, markdown.render(me.tenantId(), saved.bodyMarkdown()))
                .withThreadParticipants(participants);
        wsHub.broadcast("/topic/channels/" + dto.channelId(), MessageEvent.created(dto));
        channelAlerts.alertMessage(me.tenantId(), me.id(), dto);
        extras.unfurlChannelMessage(me.tenantId(), dto);
        return dto.withThreadParticipants(List.of());
    }

    private MessageDto broadcastUpdate(Message message, User viewer) {
        var author = userService.requireByIdInTenant(viewer.tenantId(), message.authorId());
        var attachments = attachmentHook.findForChannelMessage(message.id());
        var reactions = reactionService.groupingsFor(message.id(), viewer);
        var poll = extras.pollFor(message.id(), viewer);
        long replyCount = message.isThreadReply() ? 0L : messageService.threadReplyCount(message.id());
        var dto = extras.decorateChannelMessage(viewer.tenantId(), MessageDto.from(
                message, author, markdown.render(viewer.tenantId(), message.bodyMarkdown()),
                attachments, reactions, replyCount, List.of(), poll, null));
        wsHub.broadcast("/topic/channels/" + dto.channelId(), MessageEvent.updated(dto));
        return dto;
    }

    @Serdeable
    public record ThreadDto(MessageDto parent, List<MessageDto> replies) {}
}
