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
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AttachmentHook;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.ReadStateService;
import ai.intellistream.chat.service.SidebarService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.ChannelBrowseDto;
import ai.intellistream.chat.web.dto.ChannelDto;
import ai.intellistream.chat.web.dto.ChannelEvent;
import ai.intellistream.chat.web.dto.ChannelMemberDto;
import ai.intellistream.chat.web.dto.ChannelSidebarDto;
import ai.intellistream.chat.web.dto.CreateChannelRequest;
import ai.intellistream.chat.web.dto.InviteRequest;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.web.dto.SendMessageRequest;
import ai.intellistream.chat.web.dto.SetFavouriteRequest;
import ai.intellistream.chat.web.dto.SetMemberRoleRequest;
import ai.intellistream.chat.web.dto.UpdateChannelRequest;
import ai.intellistream.chat.web.dto.UserSearchResultDto;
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
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Controller("/api/channels")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class ChannelRestController {

    private final ChannelService channelService;
    private final MessageService messageService;
    private final MentionService mentionService;
    private final ReactionService reactionService;
    private final ReadStateService readStateService;
    private final UserService userService;
    private final SidebarService sidebarService;
    private final MarkdownRenderer markdown;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final WsHub wsHub;
    private final ChannelDestruction channelDestruction;
    private final ChannelAlertPublisher channelAlerts;
    private final AttachmentHook attachmentHook;
    private final ChannelExtrasHook extras;

    public ChannelRestController(ChannelService channelService,
                                 MessageService messageService,
                                 MentionService mentionService,
                                 ReactionService reactionService,
                                 ReadStateService readStateService,
                                 UserService userService,
                                 SidebarService sidebarService,
                                 MarkdownRenderer markdown,
                                 CurrentUser currentUser,
                                 RateLimiter rateLimiter,
                                 WsHub wsHub,
                                 ChannelDestruction channelDestruction,
                                 ChannelAlertPublisher channelAlerts,
                                 @Nullable AttachmentHook attachmentHook,
                                 @Nullable ChannelExtrasHook extras) {
        this.channelService = channelService;
        this.messageService = messageService;
        this.mentionService = mentionService;
        this.reactionService = reactionService;
        this.readStateService = readStateService;
        this.userService = userService;
        this.sidebarService = sidebarService;
        this.markdown = markdown;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.wsHub = wsHub;
        this.channelDestruction = channelDestruction;
        this.channelAlerts = channelAlerts;
        this.attachmentHook = attachmentHook != null ? attachmentHook : AttachmentHook.NOOP;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
    }

    @Get
    public List<ChannelDto> listPublic(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return channelService.listPublic(me.tenantId()).stream().map(ChannelDto::from).toList();
    }

    @Get("/search")
    public List<ChannelSidebarDto> search(@QueryValue String q,
                                          @QueryValue(defaultValue = "25") int limit,
                                          Authentication auth,
                                          TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "channel-search", 120, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("search rate exceeded");
        }
        return sidebarService.search(me, q, limit);
    }

    @Get("/browse")
    public List<ChannelBrowseDto> browse(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "channel-browse", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("browse rate exceeded");
        }
        return sidebarService.browse(me);
    }

    @Get("/mine")
    public List<ChannelDto> mine(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return channelService.listForUser(me).stream().map(ChannelDto::from).toList();
    }

    @Post
    public ChannelDto create(@Body @Valid CreateChannelRequest body,
                             Authentication auth,
                             TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "channel-create", 20, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("channel create rate exceeded");
        }
        return ChannelDto.from(channelService.create(body.name(), body.description(), body.type(),
                me, CurrentUser.isWorkspaceAdmin(auth, tenant)));
    }

    @Patch("/{id}")
    public ChannelDto update(@PathVariable Long id,
                             @Body @Valid UpdateChannelRequest body,
                             Authentication auth,
                             TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "channel-update", 20, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("channel update rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), id);
        var updated = channelService.rename(channel, body.name(), body.description(), me);
        var event = ChannelEvent.updated(updated);
        wsHub.broadcast("/topic/channels/" + id, event);
        channelAlerts.alertChannelEvent(me.tenantId(), id, event);
        return ChannelDto.from(updated);
    }

    @Post("/{id}/archive")
    public ChannelDto archive(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var archived = channelService.archive(channelService.requireById(me.tenantId(), id), me,
                CurrentUser.isWorkspaceAdmin(auth, tenant));
        var event = ChannelEvent.archived(archived);
        wsHub.broadcast("/topic/channels/" + id, event);
        channelAlerts.alertChannelEvent(me.tenantId(), id, event);
        return ChannelDto.from(archived);
    }

    @Post("/{id}/unarchive")
    public ChannelDto unarchive(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var live = channelService.unarchive(channelService.requireById(me.tenantId(), id), me,
                CurrentUser.isWorkspaceAdmin(auth, tenant));
        var event = ChannelEvent.unarchived(live);
        wsHub.broadcast("/topic/channels/" + id, event);
        channelAlerts.alertChannelEvent(me.tenantId(), id, event);
        return ChannelDto.from(live);
    }

    @Delete("/{id}")
    public HttpResponse<Void> destroy(@PathVariable Long id,
                                      @QueryValue("name") String confirmName,
                                      Authentication auth,
                                      TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        channelDestruction.destroy(channelService.requireById(me.tenantId(), id), me,
                CurrentUser.isWorkspaceAdmin(auth, tenant), confirmName);
        return HttpResponse.noContent();
    }

    @Post("/{id}/join")
    public HttpResponse<Void> join(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        channelService.join(channelService.requireById(me.tenantId(), id), me);
        return HttpResponse.noContent();
    }

    @Post("/{id}/invite")
    public HttpResponse<Void> invite(@PathVariable Long id,
                                     @Body @Valid InviteRequest body,
                                     Authentication auth,
                                     TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "user-lookup", 20, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("lookup rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), id);
        channelService.requireWriteAccess(channel, me);
        var invitee = userService.requireByUsername(me.tenantId(), body.username());
        channelService.invite(channel, invitee, me);
        return HttpResponse.noContent();
    }

    @Get("/{id}/invite-candidates")
    public List<UserSearchResultDto> inviteCandidates(
            @PathVariable Long id,
            @QueryValue(defaultValue = "") String username,
            @QueryValue(defaultValue = "") String emailDomain,
            @QueryValue(defaultValue = "true") boolean recent,
            Authentication auth,
            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "user-search", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("search rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), id);
        channelService.requireWriteAccess(channel, me);
        return userService.searchInviteCandidates(me.tenantId(), id, username, emailDomain, recent,
                        UserService.MAX_INVITE_CANDIDATES)
                .stream()
                .map(UserSearchResultDto::from)
                .toList();
    }

    @Post("/{id}/leave")
    public HttpResponse<Void> leave(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        channelService.leave(channelService.requireById(me.tenantId(), id), me);
        return HttpResponse.noContent();
    }

    @Delete("/{id}/members/{username}")
    public HttpResponse<Void> removeMember(@PathVariable Long id,
                                           @PathVariable String username,
                                           Authentication auth,
                                           TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        if (username.equals(me.username())) {
            channelService.leave(channel, me);
            return HttpResponse.noContent();
        }
        channelService.requireAdmin(channel, me);
        if (!rateLimiter.tryAcquire(me, "user-lookup", 20, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("lookup rate exceeded");
        }
        channelService.removeMember(channel, userService.requireByUsername(me.tenantId(), username), me);
        return HttpResponse.noContent();
    }

    @Put("/{id}/members/{username}/role")
    public HttpResponse<Void> setMemberRole(@PathVariable Long id,
                                            @PathVariable String username,
                                            @Body @Valid SetMemberRoleRequest body,
                                            Authentication auth,
                                            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "user-lookup", 20, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("lookup rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), id);
        channelService.requireAdmin(channel, me);
        var target = userService.requireByUsername(me.tenantId(), username);
        switch (body.role()) {
            case ADMIN -> channelService.promote(channel, target, me);
            case MEMBER -> channelService.demote(channel, target, me);
        }
        return HttpResponse.noContent();
    }

    @Get("/{id}/members")
    public List<ChannelMemberDto> members(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        channelService.requireMember(channel, me);
        var memberRows = channelService.members(channel);
        var userIds = memberRows.stream().map(m -> m.userId()).toList();
        var usersById = userService.findByIdMapInTenant(me.tenantId(), userIds);
        return memberRows.stream()
                .filter(m -> usersById.containsKey(m.userId()))
                .map(m -> ChannelMemberDto.from(m, usersById.get(m.userId())))
                .toList();
    }

    @Get("/{id}/messages")
    public List<MessageDto> messages(@PathVariable Long id,
                                     @Nullable @QueryValue Instant before,
                                     @Nullable @QueryValue Instant after,
                                     @QueryValue(defaultValue = "50") int limit,
                                     Authentication auth,
                                     TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        if (before != null && after != null) {
            throw new IllegalArgumentException("'before' and 'after' are mutually exclusive");
        }
        List<Message> rows;
        if (before != null) {
            rows = messageService.before(channel, me, before, limit);
        } else if (after != null) {
            rows = messageService.after(channel, me, after, limit);
        } else {
            rows = messageService.recent(channel, me, limit);
        }
        return hydrateMessages(rows, me, false);
    }

    @Get("/{id}/messages/around")
    public List<MessageDto> messagesAround(@PathVariable Long id,
                                           @QueryValue("messageId") Long messageId,
                                           @QueryValue(defaultValue = "25") int radius,
                                           Authentication auth,
                                           TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "msg-around", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("around rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), id);
        var rows = messageService.around(channel, me, messageId, radius);
        return hydrateMessages(rows, me, false);
    }

    @Get("/{id}/pins")
    public List<MessageDto> pins(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        var pinned = messageService.pinned(channel, me);
        if (pinned.isEmpty()) return List.of();
        var userIds = new HashSet<Long>();
        for (var m : pinned) {
            userIds.add(m.authorId());
            if (m.pinnedBy() != null) userIds.add(m.pinnedBy());
        }
        var usersById = userService.findByIdMapInTenant(me.tenantId(), userIds);
        var knownMentions = markdown.resolveMentionUsernames(me.tenantId(),
                pinned.stream().map(Message::bodyMarkdown).toList());
        return pinned.stream()
                .filter(m -> usersById.containsKey(m.authorId()))
                .map(m -> {
                    User pinner = m.pinnedBy() == null ? null : usersById.get(m.pinnedBy());
                    return MessageDto.from(m, usersById.get(m.authorId()),
                            markdown.render(m.bodyMarkdown(), knownMentions),
                            List.of(), List.of(), 0L, List.of(), null,
                            pinner == null ? null : pinner.username());
                })
                .toList();
    }

    @Post("/{id}/messages")
    public HttpResponse<MessageDto> post(@PathVariable Long id,
                                         @Body @Valid SendMessageRequest body,
                                         Authentication auth,
                                         TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "http-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("send rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), id);
        var slashed = extras.dispatchSlash(channel, me, body.body());
        if (slashed.handled()) {
            if (slashed.message() == null) {
                var notice = slashed.notice();
                if (notice != null && "error".equals(notice.level())) {
                    throw new PublicBadRequestException(notice.text());
                }
                return HttpResponse.ok();
            }
            var mentions = mentionService.usernamesForMessage(slashed.message().id());
            var knownMentions = mentions.isEmpty() ? java.util.Set.<String>of()
                    : mentions.stream().map(s -> s.toLowerCase(java.util.Locale.ROOT))
                            .collect(java.util.stream.Collectors.toSet());
            var poll = extras.pollFor(slashed.message().id(), me);
            var commandDto = MessageDto.from(slashed.message(), me,
                    markdown.render(slashed.message().bodyMarkdown(), knownMentions),
                    List.of(), List.of(), 0L, mentions, poll, null);
            wsHub.broadcast("/topic/channels/" + id, MessageEvent.created(commandDto));
            channelAlerts.alertMessage(me.tenantId(), me.id(), commandDto);
            extras.unfurlChannelMessage(me.tenantId(), commandDto);
            return HttpResponse.ok(commandDto);
        }
        var posted = messageService.postWithMentions(channel, me, body.body());
        var saved = posted.message();
        var dto = MessageDto.from(saved, me, markdown.render(me.tenantId(), saved.bodyMarkdown()),
                List.of(), List.of(), 0L, posted.mentionedUsernames(), null, null);
        wsHub.broadcast("/topic/channels/" + id, MessageEvent.created(dto));
        channelAlerts.alertMessage(me.tenantId(), me.id(), dto);
        extras.unfurlChannelMessage(me.tenantId(), dto);
        return HttpResponse.ok(dto);
    }

    @Put("/{id}/favourite")
    public Map<String, Boolean> setFavourite(@PathVariable Long id,
                                             @Body @Valid SetFavouriteRequest body,
                                             Authentication auth,
                                             TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        return Map.of("favourite", channelService.setFavourite(channel, me, body.favourite()));
    }

    @Post("/{id}/read")
    public HttpResponse<Void> markRead(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        if (channelService.isMember(channel, me)) {
            readStateService.markRead(channel, me);
        }
        return HttpResponse.noContent();
    }

    private List<MessageDto> hydrateMessages(List<Message> rows, User viewer, boolean includePinner) {
        if (rows.isEmpty()) return List.of();
        var msgIds = rows.stream().map(Message::id).toList();
        var userIds = new HashSet<Long>();
        for (var m : rows) {
            userIds.add(m.authorId());
            if (includePinner && m.pinnedBy() != null) userIds.add(m.pinnedBy());
        }
        var usersById = userService.findByIdMapInTenant(viewer.tenantId(), userIds);
        var attachments = attachmentHook.findForChannelMessages(msgIds);
        var reactions = reactionService.groupingsFor(msgIds, viewer);
        var replyCounts = messageService.threadReplyCounts(msgIds);
        var polls = extras.pollsForMessages(msgIds, viewer);
        var knownMentions = markdown.resolveMentionUsernames(viewer.tenantId(),
                rows.stream().map(Message::bodyMarkdown).toList());
        var dtos = rows.stream()
                .filter(m -> usersById.containsKey(m.authorId()))
                .map(m -> MessageDto.from(
                        m,
                        usersById.get(m.authorId()),
                        markdown.render(m.bodyMarkdown(), knownMentions),
                        attachments.getOrDefault(m.id(), List.of()),
                        reactions.getOrDefault(m.id(), List.of()),
                        replyCounts.getOrDefault(m.id(), 0L),
                        List.of(),
                        polls.get(m.id()),
                        includePinner && m.pinnedBy() != null && usersById.containsKey(m.pinnedBy())
                                ? usersById.get(m.pinnedBy()).username() : null))
                .toList();
        return extras.decorateChannelMessages(viewer.tenantId(), dtos);
    }
}
