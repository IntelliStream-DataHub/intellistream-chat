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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationAttachment;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.CounterpartUserRow;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AttachmentHook;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ConversationAttachmentService;
import ai.intellistream.chat.service.ConversationReactionService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.AddGroupMemberRequest;
import ai.intellistream.chat.web.dto.ConversationAttachmentDto;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.ConversationEvent;
import ai.intellistream.chat.web.dto.ConversationMemberDto;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.CreateGroupRequest;
import ai.intellistream.chat.web.dto.EditMessageRequest;
import ai.intellistream.chat.web.dto.HtmlPreviewDto;
import ai.intellistream.chat.web.dto.MarkdownPreviewDto;
import ai.intellistream.chat.web.dto.ReactionRequest;
import ai.intellistream.chat.web.dto.SendMessageRequest;
import ai.intellistream.chat.web.dto.StartDirectRequest;
import ai.intellistream.chat.ws.ConversationAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Patch;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

@Controller("/api/conversations")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class ConversationRestController {

    private final ConversationService conversations;
    private final UserService userService;
    private final CurrentUser currentUser;
    private final MarkdownRenderer markdown;
    private final ConversationAttachmentService attachments;
    private final ConversationReactionService reactions;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;
    private final ConversationAlertPublisher alerts;
    private final AttachmentHook attachmentHook;
    private final ChannelExtrasHook extras;

    public ConversationRestController(ConversationService conversations,
                                      UserService userService,
                                      CurrentUser currentUser,
                                      MarkdownRenderer markdown,
                                      ConversationAttachmentService attachments,
                                      ConversationReactionService reactions,
                                      WsHub wsHub,
                                      RateLimiter rateLimiter,
                                      ConversationAlertPublisher alerts,
                                      @Nullable AttachmentHook attachmentHook,
                                      @Nullable ChannelExtrasHook extras) {
        this.conversations = conversations;
        this.userService = userService;
        this.currentUser = currentUser;
        this.markdown = markdown;
        this.attachments = attachments;
        this.reactions = reactions;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
        this.alerts = alerts;
        this.attachmentHook = attachmentHook != null ? attachmentHook : AttachmentHook.NOOP;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
    }

    @Get
    public List<ConversationDto> list(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var convs = conversations.listForUser(me);
        var directIds = convs.stream()
                .filter(c -> c.type() == ConversationType.DIRECT)
                .map(Conversation::id)
                .toList();
        var counterparts = conversations.counterpartsFor(directIds, me);
        return convs.stream()
                .map(c -> toDto(c, c.type() == ConversationType.DIRECT ? counterparts.get(c.id()) : null))
                .toList();
    }

    @Post("/direct")
    public ConversationDto startDirect(@Body @Valid StartDirectRequest request,
                                       Authentication auth,
                                       TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "user-lookup", 20);
        var other = userService.requireByUsername(me.tenantId(), request.username());
        var conv = conversations.directBetween(me, other);
        return ConversationDto.of(conv, other);
    }

    @Post("/group")
    public ConversationDto createGroup(@Body @Valid CreateGroupRequest request,
                                       Authentication auth,
                                       TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "user-lookup", 20);
        var memberNames = request.members().stream()
                .filter(u -> u != null && !u.isBlank())
                .map(String::trim)
                .filter(u -> !u.equalsIgnoreCase(me.username()))
                .distinct()
                .toList();
        if (memberNames.isEmpty()) {
            throw new PublicBadRequestException("A group needs at least one other member besides yourself.");
        }
        if (memberNames.size() > 50) {
            throw new PublicBadRequestException("A group can be seeded with at most 50 members at once.");
        }
        var distinctLower = memberNames.stream()
                .map(n -> n.toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        var seed = userService.findAllByUsernamesIgnoreCase(me.tenantId(), distinctLower);
        if (seed.size() != distinctLower.size()) {
            throw new PublicBadRequestException("One or more of those members could not be found.");
        }
        var conv = conversations.createGroup(request.title(), me, seed);
        return ConversationDto.of(conv, null);
    }

    @Get("/{id}/members")
    public List<ConversationMemberDto> members(@PathVariable Long id,
                                               Authentication auth,
                                               TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var conv = conversations.requireById(me.tenantId(), id);
        conversations.requireMember(conv, me);
        var memberRows = conversations.members(conv);
        var usersById = userService.findByIdMapInTenant(me.tenantId(),
                memberRows.stream().map(m -> m.userId()).toList());
        return memberRows.stream()
                .filter(m -> usersById.containsKey(m.userId()))
                .map(m -> ConversationMemberDto.from(m, usersById.get(m.userId())))
                .toList();
    }

    @Post("/{id}/members")
    public ConversationMemberDto addMember(@PathVariable Long id,
                                           @Body @Valid AddGroupMemberRequest request,
                                           Authentication auth,
                                           TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "user-lookup", 20);
        var conv = conversations.requireById(me.tenantId(), id);
        // Authorize BEFORE resolving username so non-members cannot use this as a username oracle.
        conversations.requireMember(conv, me);
        var invitee = userService.requireByUsername(me.tenantId(), request.username());
        var membership = conversations.addToGroup(conv, invitee, me);
        wsHub.broadcast("/topic/conversations/" + id,
                ConversationEvent.memberAdded(id, invitee.username()));
        return ConversationMemberDto.from(membership, invitee);
    }

    @Post("/{id}/leave")
    public HttpResponse<Void> leave(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var conv = conversations.requireById(me.tenantId(), id);
        conversations.leave(conv, me);
        wsHub.broadcast("/topic/conversations/" + id, ConversationEvent.memberLeft(id, me.username()));
        return HttpResponse.noContent();
    }

    @Get("/{id}/messages")
    public List<ConversationMessageDto> messages(@PathVariable Long id,
                                                 @Nullable @QueryValue Instant after,
                                                 Authentication auth,
                                                 TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var conv = conversations.requireById(me.tenantId(), id);
        var rows = after != null ? conversations.after(conv, me, after, 50)
                : conversations.recent(conv, me, 50);
        return renderAll(id, rows, me, null);
    }

    @Get("/messages/{messageId}/thread")
    public ConversationThreadDto thread(@PathVariable Long messageId,
                                        Authentication auth,
                                        TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var parent = conversations.requireMessageById(messageId);
        if (!java.util.Objects.equals(parent.tenantId(), me.tenantId())) {
            throw new ResourceNotFoundException("Message not found: " + messageId);
        }
        var conv = conversations.requireById(me.tenantId(), parent.conversationId());
        conversations.requireMember(conv, me);
        var replies = conversations.threadReplies(messageId, me);
        var all = new ArrayList<ConversationMessage>(1 + replies.size());
        all.add(parent);
        all.addAll(replies);
        var hydrated = renderAll(conv.id(), all, me, (long) replies.size());
        if (hydrated.isEmpty() || !parent.id().equals(hydrated.getFirst().id())) {
            throw new ResourceNotFoundException("Message not found: " + messageId);
        }
        return new ConversationThreadDto(hydrated.getFirst(), hydrated.subList(1, hydrated.size()));
    }

    @Post("/messages/{messageId}/replies")
    public ConversationMessageDto reply(@PathVariable Long messageId,
                                        @Body @Valid SendMessageRequest body,
                                        Authentication auth,
                                        TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-reply", 30);
        var saved = conversations.replyInThread(messageId, me, body.body());
        var conv = conversations.requireById(me.tenantId(), saved.conversationId());
        var participants = conversations.threadParticipants(messageId, me);
        var dto = ConversationMessageDto.from(saved, me,
                markdown.renderInConversation(me.tenantId(), saved.bodyMarkdown()),
                List.of(), List.of(), 0L, participants);
        wsHub.broadcast("/topic/conversations/" + dto.conversationId(), dto);
        extras.unfurlConversationMessage(me.tenantId(), dto);
        alerts.alert(conv, saved, me, participants);
        return dto;
    }

    @Post("/{id}/read")
    public HttpResponse<Void> markRead(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var conv = conversations.requireById(me.tenantId(), id);
        if (conversations.isMember(conv, me)) {
            conversations.markRead(conv, me);
        }
        return HttpResponse.noContent();
    }

    @Patch("/messages/{messageId}")
    public ConversationMessageDto editMessage(@PathVariable Long messageId,
                                              @Body @Valid EditMessageRequest body,
                                              Authentication auth,
                                              TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-msg-edit", 30);
        var updated = conversations.editMessage(messageId, me, body.body());
        var dto = broadcastUpdate(updated, me);
        if (dto.linkPreview() == null) {
            extras.unfurlConversationMessage(me.tenantId(), dto);
        }
        return dto;
    }

    @Delete("/messages/{messageId}")
    public HttpResponse<Void> deleteMessage(@PathVariable Long messageId,
                                            Authentication auth,
                                            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-msg-delete", 30);
        var deleted = conversations.deleteMessage(messageId, me, CurrentUser.isWorkspaceAdmin(auth, tenant));
        wsHub.broadcast("/topic/conversations/" + deleted.conversationId(),
                ConversationEvent.messageDeleted(deleted.conversationId(), deleted.id(), deleted.parentId()));
        return HttpResponse.noContent();
    }

    @Post("/messages/{messageId}/reactions")
    public ConversationMessageDto addReaction(@PathVariable Long messageId,
                                              @Body @Valid ReactionRequest body,
                                              Authentication auth,
                                              TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-reaction-toggle", 60);
        var message = reactions.addReaction(messageId, me, body.emoji());
        return broadcastUpdate(message, me);
    }

    @Delete("/messages/{messageId}/reactions/{emoji}")
    public HttpResponse<Void> removeReaction(@PathVariable Long messageId,
                                             @PathVariable String emoji,
                                             Authentication auth,
                                             TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-reaction-toggle", 60);
        var message = reactions.removeReaction(messageId, me, emoji);
        broadcastUpdate(message, me);
        return HttpResponse.noContent();
    }

    @Post("/{id}/messages")
    public ConversationMessageDto sendMessage(@PathVariable Long id,
                                              @Body @Valid SendMessageRequest body,
                                              Authentication auth,
                                              TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-http-send", 30);
        var conv = conversations.requireById(me.tenantId(), id);
        var saved = conversations.post(conv, me, body.body());
        var dto = ConversationMessageDto.from(saved, me,
                markdown.renderInConversation(me.tenantId(), saved.bodyMarkdown()));
        wsHub.broadcast("/topic/conversations/" + id, dto);
        extras.unfurlConversationMessage(me.tenantId(), dto);
        alerts.alert(conv, saved, me);
        return dto;
    }

    @Post("/{conversationId}/attachments")
    @Consumes(MediaType.ALL)
    public ConversationMessageDto uploadAttachment(@PathVariable Long conversationId,
                                                   ServerHttpRequest<?> request,
                                                   Authentication auth,
                                                   TenantContext tenant) throws IOException {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-attachment-upload", 10);
        var conv = conversations.requireById(me.tenantId(), conversationId);
        var maxBytes = currentUser.uploadCapBytes(auth, tenant);
        ConversationAttachmentService.UploadResult result;
        try (var upload = RawUpload.from(request, true)) {
            result = attachments.upload(conv, me, upload.filename(), upload.contentType(),
                    upload.declaredLength(), maxBytes, upload.caption(), upload.body());
        }
        var message = result.message();
        var dto = ConversationMessageDto.from(message, me,
                markdown.renderInConversation(me.tenantId(), message.bodyMarkdown()),
                List.of(ConversationAttachmentDto.from(conversationId, result.attachment())),
                List.of(), 0L, List.of());
        wsHub.broadcast("/topic/conversations/" + conversationId, dto);
        extras.unfurlConversationMessage(me.tenantId(), dto);
        alerts.alert(conv, message, me);
        return dto;
    }

    @Get("/{conversationId}/attachments/{attachmentId}/markdown")
    public MarkdownPreviewDto markdownPreview(@PathVariable Long conversationId,
                                              @PathVariable Long attachmentId,
                                              Authentication auth,
                                              TenantContext tenant) throws IOException {
        var attachment = requireForPreview(conversationId, attachmentId, auth, tenant);
        return AttachmentPreviews.markdown(attachment.filename(), attachment.contentType(),
                attachments.resolve(attachment), markdown);
    }

    @Get("/{conversationId}/attachments/{attachmentId}/html")
    public HtmlPreviewDto htmlPreview(@PathVariable Long conversationId,
                                      @PathVariable Long attachmentId,
                                      Authentication auth,
                                      TenantContext tenant) throws IOException {
        var attachment = requireForPreview(conversationId, attachmentId, auth, tenant);
        return AttachmentPreviews.html(attachment.filename(), attachment.contentType(),
                attachments.resolve(attachment));
    }

    private ConversationAttachment requireForPreview(Long conversationId,
                                                     Long attachmentId,
                                                     Authentication auth,
                                                     TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-attachment-preview", 30);
        try {
            return attachments.requireForDownload(conversationId, attachmentId, me);
        } catch (NoSuchElementException ex) {
            throw new ResourceNotFoundException("Attachment not found");
        }
    }

    @Get("/{conversationId}/attachments/{attachmentId}/download")
    public HttpResponse<?> downloadAttachment(@PathVariable Long conversationId,
                                              @PathVariable Long attachmentId,
                                              @Nullable @QueryValue("disposition") String dispositionParam,
                                              HttpRequest<?> request,
                                              Authentication auth,
                                              TenantContext tenant) throws IOException {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "dm-attachment-download", 200);
        ConversationAttachment attachment;
        try {
            attachment = attachments.requireForDownload(conversationId, attachmentId, me);
        } catch (NoSuchElementException ex) {
            return HttpResponse.notFound();
        }
        var path = attachments.resolve(attachment);
        var etag = "\"" + attachment.storageKey() + "\"";
        return UploadParts.fileResponse(request, path,
                attachment.filename(), attachment.contentType(), dispositionParam, etag);
    }

    private List<ConversationMessageDto> renderAll(long conversationId,
                                                   List<ConversationMessage> rows,
                                                   User viewer,
                                                   @Nullable Long knownFirstReplyCount) {
        if (rows.isEmpty()) return List.of();
        var msgIds = rows.stream().map(ConversationMessage::id).toList();
        var authorIds = new HashSet<Long>();
        for (var m : rows) authorIds.add(m.authorId());
        var usersById = userService.findByIdMapInTenant(viewer.tenantId(), authorIds);
        var attachmentMap = attachmentHook.findForConversationMessages(conversationId, msgIds);
        var reactionMap = reactions.groupingsFor(msgIds, viewer);
        var replyCounts = knownFirstReplyCount != null
                ? Map.of(rows.getFirst().id(), knownFirstReplyCount)
                : conversations.threadReplyCounts(msgIds);
        var knownMentions = markdown.resolveMentionUsernames(viewer.tenantId(),
                rows.stream().map(ConversationMessage::bodyMarkdown).toList());
        var dtos = rows.stream()
                .filter(m -> usersById.containsKey(m.authorId()))
                .map(m -> ConversationMessageDto.from(
                        m,
                        usersById.get(m.authorId()),
                        markdown.renderInConversation(m.bodyMarkdown(), knownMentions),
                        attachmentMap.getOrDefault(m.id(), List.of()),
                        reactionMap.getOrDefault(m.id(), List.of()),
                        replyCounts.getOrDefault(m.id(), 0L),
                        List.of()))
                .toList();
        return extras.decorateConversationMessages(viewer.tenantId(), dtos);
    }

    private ConversationMessageDto broadcastUpdate(ConversationMessage message, User viewer) {
        var author = userService.requireByIdInTenant(viewer.tenantId(), message.authorId());
        var atts = attachmentHook.findForConversationMessage(message.conversationId(), message.id());
        var rs = reactions.groupingsFor(message.id(), viewer);
        var dto = extras.decorateConversationMessage(viewer.tenantId(), ConversationMessageDto.from(
                message, author, markdown.renderInConversation(viewer.tenantId(), message.bodyMarkdown()),
                atts, rs, conversations.threadReplyCount(message.id()), List.of()));
        wsHub.broadcast("/topic/conversations/" + dto.conversationId(),
                ConversationEvent.messageUpdated(dto));
        return dto;
    }

    private static ConversationDto toDto(Conversation c, @Nullable CounterpartUserRow counterpart) {
        if (c.isSelfDirect()) {
            return new ConversationDto(c.id(), c.type(), ConversationDto.SELF_TITLE,
                    null, null, false, 0L, 0L, ai.intellistream.chat.domain.NotificationLevel.DEFAULT);
        }
        if (c.type() == ConversationType.DIRECT && counterpart != null) {
            String title = counterpart.displayName() == null ? counterpart.username() : counterpart.displayName();
            return new ConversationDto(c.id(), c.type(), title,
                    counterpart.username(), counterpart.displayName(),
                    counterpart.hasAvatar(), counterpart.avatarVersion(),
                    0L, ai.intellistream.chat.domain.NotificationLevel.DEFAULT);
        }
        return ConversationDto.of(c, null);
    }

    private void requireRate(User me, String action, int perMinute) {
        if (!rateLimiter.tryAcquire(me, action, perMinute, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException(action + " rate exceeded");
        }
    }

    @Serdeable
    public record ConversationThreadDto(ConversationMessageDto parent, List<ConversationMessageDto> replies) {}
}
