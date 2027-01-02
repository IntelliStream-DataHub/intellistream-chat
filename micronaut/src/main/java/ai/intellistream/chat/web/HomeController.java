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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationAttachmentService;
import ai.intellistream.chat.service.ConversationReactionService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.NotificationPreferenceService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.ReadStateService;
import ai.intellistream.chat.service.SidebarService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.AttachmentDto;
import ai.intellistream.chat.web.dto.ConversationAttachmentDto;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.views.ModelAndView;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Controller
@ExecuteOn(TaskExecutors.BLOCKING)
public class HomeController {

    private final SidebarService sidebarService;
    private final ChannelService channelService;
    private final MessageService messageService;
    private final AttachmentService attachmentService;
    private final ReactionService reactionService;
    private final ConversationReactionService conversationReactionService;
    private final ReadStateService readStateService;
    private final ConversationService conversationService;
    private final ConversationAttachmentService conversationAttachmentService;
    private final PollService pollService;
    private final NotificationPreferenceService notificationPreferences;
    private final MarkdownRenderer markdown;
    private final CurrentUser currentUser;
    private final UserService userService;
    private final LinkPreviews linkPreviews;
    private final TimeFormats timeFormats;

    public HomeController(SidebarService sidebarService,
                          ChannelService channelService,
                          MessageService messageService,
                          AttachmentService attachmentService,
                          ReactionService reactionService,
                          ConversationReactionService conversationReactionService,
                          ReadStateService readStateService,
                          ConversationService conversationService,
                          ConversationAttachmentService conversationAttachmentService,
                          PollService pollService,
                          NotificationPreferenceService notificationPreferences,
                          MarkdownRenderer markdown,
                          CurrentUser currentUser,
                          UserService userService,
                          LinkPreviews linkPreviews,
                          TimeFormats timeFormats) {
        this.sidebarService = sidebarService;
        this.channelService = channelService;
        this.messageService = messageService;
        this.attachmentService = attachmentService;
        this.reactionService = reactionService;
        this.conversationReactionService = conversationReactionService;
        this.readStateService = readStateService;
        this.conversationService = conversationService;
        this.conversationAttachmentService = conversationAttachmentService;
        this.pollService = pollService;
        this.notificationPreferences = notificationPreferences;
        this.markdown = markdown;
        this.currentUser = currentUser;
        this.userService = userService;
        this.linkPreviews = linkPreviews;
        this.timeFormats = timeFormats;
    }

    @Get("/")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @Produces(MediaType.TEXT_HTML)
    public HttpResponse<?> index(@Nullable Authentication auth) {
        if (auth != null) {
            return HttpResponse.seeOther(URI.create("/channels"));
        }
        return HttpResponse.ok(new ModelAndView<>("landing", new HashMap<String, Object>()));
    }

    @Get("/channels")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> channels(Authentication auth,
                                                      TenantContext tenant,
                                                      HttpRequest<?> request) {
        var me = currentUser.resolve(auth, tenant);
        var model = new HashMap<String, Object>();
        model.put("me", me);
        timeFormats.into(model, me, request);
        model.put("sidebar", sidebarService.joinedFor(me));
        model.put("conversations", listDirectConversations(me));
        model.put("activeChannelId", null);
        model.put("activeChannel", null);
        model.put("activeConversationId", null);
        model.put("messages", List.of());
        model.put("isMember", false);
        model.put("isAdmin", false);
        return new ModelAndView<>("channels", model);
    }

    @Get("/channels/{id}")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> channel(@PathVariable Long id,
                                                     @QueryValue("m") @Nullable Long anchorMessageId,
                                                     Authentication auth,
                                                     TenantContext tenant,
                                                     HttpRequest<?> request) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        var membershipOpt = channelService.membership(channel, me);
        boolean member = membershipOpt.isPresent();
        if (!member && channel.type() == ChannelType.PRIVATE) {
            // Return 404 identical to nonexistent/cross-tenant channel IDs so the HTML page
            // never echoes private channel names or queries member counts for non-members.
            throw new ResourceNotFoundException("Channel not found: " + id);
        }
        boolean admin = membershipOpt.map(m -> m.role() == ChannelRole.ADMIN).orElse(false);

        var model = new HashMap<String, Object>();
        timeFormats.into(model, me, request);

        List<MessageDto> messages = List.of();
        boolean centeredOnAnchor = false;
        long pinCount = 0L;
        try {
            List<Message> rows = (anchorMessageId != null)
                    ? safeAround(channel, me, anchorMessageId)
                    : null;
            if (rows == null) {
                rows = messageService.recent(channel, me, 50);
            } else {
                centeredOnAnchor = true;
            }
            var rowIds = rows.stream().map(Message::id).toList();
            var attachments = attachmentService.findForMessages(rowIds);
            var reactions = reactionService.groupingsFor(rowIds, me);
            var replyCounts = messageService.threadReplyCounts(rowIds);
            var polls = pollService.pollsForMessages(rowIds, me);
            var knownMentions = markdown.resolveMentionUsernames(me.tenantId(),
                    rows.stream().map(Message::bodyMarkdown).toList());
            var authorIds = new HashSet<Long>();
            for (var r : rows) authorIds.add(r.authorId());
            var authors = userService.findByIdMapInTenant(me.tenantId(), authorIds);
            var built = new ArrayList<MessageDto>(rows.size());
            for (var m : rows) {
                var author = authors.get(m.authorId());
                if (author == null) continue;
                built.add(MessageDto.from(m, author,
                        markdown.render(m.bodyMarkdown(), knownMentions),
                        attachments.getOrDefault(m.id(), List.of()).stream()
                                .map(AttachmentDto::from).toList(),
                        reactions.getOrDefault(m.id(), List.of()),
                        replyCounts.getOrDefault(m.id(), 0L),
                        List.of(),
                        polls.get(m.id()),
                        null));
            }
            messages = linkPreviews.decorate(me.tenantId(), built);
            pinCount = messageService.pinnedCount(channel);
        } catch (AccessDeniedException denied) {
            // Concurrent leave/kick race on a private channel between the membership check
            // and message load: fail closed with 404 rather than leaking metadata.
            throw new ResourceNotFoundException("Channel not found: " + id);
        }

        if (member) {
            readStateService.markRead(channel, me);
        }

        model.put("me", me);
        model.put("sidebar", sidebarService.joinedFor(me));
        model.put("conversations", listDirectConversations(me));
        model.put("activeChannelId", channel.id());
        model.put("activeChannel", channel);
        model.put("activeConversationId", null);
        model.put("messages", messages);
        model.put("isMember", member);
        model.put("isAdmin", admin);
        model.put("memberCount", channelService.memberCount(channel));
        model.put("pinCount", pinCount);
        model.put("notifyLevel", membershipOpt.map(ChannelMember::notifyLevel).orElse(null));
        model.put("notifyDefault", notificationPreferences.accountDefault(me));
        model.put("emailNotify",
                membershipOpt.map(m -> notificationPreferences.emailFor(m, me)).orElse(null));
        model.put("accountEmailDefault", notificationPreferences.accountEmailDefault(me));
        model.put("centeredOnAnchor", centeredOnAnchor);
        model.put("anchorMessageId", centeredOnAnchor ? anchorMessageId : null);
        return new ModelAndView<>("channels", model);
    }

    private @Nullable List<Message> safeAround(Channel channel, User me, Long anchorId) {
        try {
            return messageService.around(channel, me, anchorId, 25);
        } catch (IllegalArgumentException | ResourceNotFoundException unknownAnchor) {
            return null;
        }
    }

    @Get("/conversations/{id}")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> conversation(@PathVariable Long id,
                                                          Authentication auth,
                                                          TenantContext tenant,
                                                          HttpRequest<?> request) {
        var me = currentUser.resolve(auth, tenant);
        var model = new HashMap<String, Object>();
        timeFormats.into(model, me, request);
        var conversation = conversationService.requireById(me.tenantId(), id);
        var rows = conversationService.recent(conversation, me, 50);
        var rowIds = rows.stream().map(ConversationMessage::id).toList();
        var attachmentMap = conversationAttachmentService.findForMessages(rowIds);
        var reactionMap = conversationReactionService.groupingsFor(rowIds, me);
        var replyCounts = conversationService.threadReplyCounts(rowIds);
        var knownMentions = markdown.resolveMentionUsernames(me.tenantId(),
                rows.stream().map(ConversationMessage::bodyMarkdown).toList());
        var authorIds = new HashSet<Long>();
        for (var r : rows) authorIds.add(r.authorId());
        var activeMembers = conversationService.members(conversation);
        for (var cm : activeMembers) authorIds.add(cm.userId());
        var usersById = userService.findByIdMapInTenant(me.tenantId(), authorIds);

        var built = new ArrayList<ConversationMessageDto>(rows.size());
        for (var m : rows) {
            var author = usersById.get(m.authorId());
            if (author == null) continue;
            built.add(ConversationMessageDto.from(m, author,
                    markdown.renderInConversation(m.bodyMarkdown(), knownMentions),
                    attachmentMap.getOrDefault(m.id(), List.of()).stream()
                            .map(a -> ConversationAttachmentDto.from(conversation.id(), a)).toList(),
                    reactionMap.getOrDefault(m.id(), List.of()),
                    replyCounts.getOrDefault(m.id(), 0L),
                    List.of()));
        }
        var messages = linkPreviews.decorateConversation(me.tenantId(), built);

        User other = conversation.type() == ConversationType.DIRECT
                ? activeMembers.stream()
                        .filter(cm -> !cm.userId().equals(me.id()))
                        .map(cm -> usersById.get(cm.userId()))
                        .filter(java.util.Objects::nonNull)
                        .findFirst().orElse(null)
                : null;

        var lastReadAt = conversationService.markReadReturningPrevious(conversation, me);
        var levels = conversationService.notifyLevelsFor(me);
        var notifyLevel = levels.get(conversation.id());

        model.put("me", me);
        model.put("sidebar", sidebarService.joinedFor(me));
        model.put("conversations", listDirectConversations(me, levels));
        model.put("activeConversationId", conversation.id());
        model.put("activeChannelId", null);
        model.put("activeConversation", ConversationDto.of(conversation, other, 0L, notifyLevel));
        model.put("conversationNotifyLevel", notifyLevel == null ? NotificationLevel.DEFAULT : notifyLevel);
        model.put("messages", messages);
        model.put("lastReadAt", lastReadAt);
        model.put("conversationIsSolo", activeMembers.size() == 1);
        model.put("memberCount", activeMembers.size());
        model.put("isAdmin", CurrentUser.isWorkspaceAdmin(auth, tenant));
        return new ModelAndView<>("conversation", model);
    }

    private List<ConversationDto> listDirectConversations(User me) {
        return listDirectConversations(me, conversationService.notifyLevelsFor(me));
    }

    private List<ConversationDto> listDirectConversations(User me, Map<Long, NotificationLevel> levels) {
        var convs = conversationService.listForUser(me);
        var ids = convs.stream().map(Conversation::id).toList();
        var unread = conversationService.unreadCounts(me, ids);
        var directIds = convs.stream()
                .filter(c -> c.type() == ConversationType.DIRECT)
                .map(Conversation::id)
                .toList();
        var counterparts = conversationService.counterpartsFor(directIds, me);
        var counterpartUserIds = counterparts.values().stream()
                .map(ai.intellistream.chat.repository.CounterpartUserRow::userId)
                .toList();
        var counterpartUsers = userService.findByIdMapInTenant(me.tenantId(), counterpartUserIds);
        return convs.stream()
                .map(c -> {
                    var cp = c.type() == ConversationType.DIRECT ? counterparts.get(c.id()) : null;
                    User other = cp == null ? null : counterpartUsers.get(cp.userId());
                    return ConversationDto.of(c, other,
                            unread.getOrDefault(c.id(), 0L),
                            levels.get(c.id()));
                })
                .toList();
    }
}
