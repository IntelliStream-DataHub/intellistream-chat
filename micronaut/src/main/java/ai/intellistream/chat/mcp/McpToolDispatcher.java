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

package ai.intellistream.chat.mcp;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.LinkPreviews;
import ai.intellistream.chat.web.dto.AttachmentDto;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.ConversationAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tool registry and execution layer for the IntelliStream Chat MCP server.
 *
 * <p><strong>Tenant pinning &amp; least privilege:</strong> Every tool executes under the already
 * resolved, tenant-pinned {@link User} ({@code me.tenantId()}) and {@link TenantContext}. All
 * channel, conversation, directory, reaction, and Lucene search queries are scoped strictly to
 * {@code me.tenantId()}, and {@code search_messages} always passes {@code admin = false} so
 * personal API keys and MCP clients never elevate to {@code ScopeKind.EVERYWHERE} or admin tools.
 *
 * <p><strong>Shared rate limits:</strong> Action-specific budgets ({@code http-send},
 * {@code dm-http-send}, {@code search}, {@code user-search}, {@code reaction-toggle}) reuse the
 * same {@link RateLimiter} action keys as the REST controllers so MCP clients cannot bypass
 * per-user REST budgets; {@link McpController} additionally enforces outer HTTP and tool-call caps.
 */
@Singleton
public class McpToolDispatcher {

    private static final int MAX_MESSAGES_LIMIT = 50;
    private static final int DEFAULT_MESSAGES_LIMIT = 20;
    private static final int MAX_USERS_LIMIT = 50;

    private final ChannelService channelService;
    private final MessageService messageService;
    private final MentionService mentionService;
    private final ConversationService conversationService;
    private final SearchService searchService;
    private final UserService userService;
    private final ReactionService reactionService;
    private final AttachmentService attachmentService;
    private final PollService pollService;
    private final MarkdownRenderer markdown;
    private final WsHub wsHub;
    private final ChannelAlertPublisher channelAlerts;
    private final ConversationAlertPublisher conversationAlerts;
    private final LinkPreviews linkPreviews;
    private final RateLimiter rateLimiter;
    private final JsonMapper mapper = McpProtocol.WIRE_MAPPER;

    private final List<Map<String, Object>> toolDefinitions;

    public McpToolDispatcher(ChannelService channelService,
                             MessageService messageService,
                             MentionService mentionService,
                             ConversationService conversationService,
                             SearchService searchService,
                             UserService userService,
                             ReactionService reactionService,
                             AttachmentService attachmentService,
                             PollService pollService,
                             MarkdownRenderer markdown,
                             WsHub wsHub,
                             ChannelAlertPublisher channelAlerts,
                             ConversationAlertPublisher conversationAlerts,
                             LinkPreviews linkPreviews,
                             RateLimiter rateLimiter) {
        this.channelService = channelService;
        this.messageService = messageService;
        this.mentionService = mentionService;
        this.conversationService = conversationService;
        this.searchService = searchService;
        this.userService = userService;
        this.reactionService = reactionService;
        this.attachmentService = attachmentService;
        this.pollService = pollService;
        this.markdown = markdown;
        this.wsHub = wsHub;
        this.channelAlerts = channelAlerts;
        this.conversationAlerts = conversationAlerts;
        this.linkPreviews = linkPreviews;
        this.rateLimiter = rateLimiter;
        this.toolDefinitions = buildDefinitions();
    }

    public List<Map<String, Object>> definitions() {
        return toolDefinitions;
    }

    public Map<String, Object> call(User me, TenantContext tenant, String toolName, @Nullable JsonNode args) {
        return switch (toolName) {
            case "whoami" -> McpProtocol.toolJsonResult(mapper, whoami(me, tenant));
            case "list_channels" -> McpProtocol.toolJsonResult(mapper, listChannels(me, args));
            case "list_conversations" -> McpProtocol.toolJsonResult(mapper, listConversations(me));
            case "list_users" -> McpProtocol.toolJsonResult(mapper, listUsers(me, args));
            case "send_channel_message" -> McpProtocol.toolJsonResult(mapper, sendChannelMessage(me, args));
            case "send_direct_message" -> McpProtocol.toolJsonResult(mapper, sendDirectMessage(me, args));
            case "get_channel_messages" -> McpProtocol.toolJsonResult(mapper, getChannelMessages(me, args));
            case "get_conversation_messages" -> McpProtocol.toolJsonResult(mapper, getConversationMessages(me, args));
            case "search_messages" -> McpProtocol.toolJsonResult(mapper, searchMessages(me, args));
            case "add_reaction" -> McpProtocol.toolJsonResult(mapper, addReaction(me, args));
            default -> throw new UnknownToolException("Unknown tool: " + toolName);
        };
    }

    public static final class UnknownToolException extends RuntimeException {
        public UnknownToolException(String message) { super(message); }
    }

    private Map<String, Object> whoami(User me, TenantContext tenant) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", me.id());
        out.put("username", me.username());
        out.put("displayName", me.displayName());
        out.put("email", me.email());
        out.put("tenantSlug", tenant.slug());
        out.put("tenantName", tenant.name());
        return out;
    }

    private List<Map<String, Object>> listChannels(User me, @Nullable JsonNode args) {
        boolean includePublic = boolArg(args, "include_public", false);
        var joined = channelService.listForUser(me);
        var seen = new HashSet<Long>();
        var out = new ArrayList<Map<String, Object>>();
        for (var ch : joined) {
            seen.add(ch.id());
            out.add(channelSummary(ch, true));
        }
        if (includePublic) {
            for (var ch : channelService.listPublic(me.tenantId())) {
                if (seen.add(ch.id())) {
                    out.add(channelSummary(ch, false));
                }
            }
        }
        return out;
    }

    private List<Map<String, Object>> listConversations(User me) {
        var convs = conversationService.listForUser(me);
        var directIds = convs.stream()
                .filter(c -> c.type() == ConversationType.DIRECT)
                .map(Conversation::id)
                .toList();
        var counterparts = conversationService.counterpartsFor(directIds, me);
        var out = new ArrayList<Map<String, Object>>(convs.size());
        for (var c : convs) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", c.id());
            row.put("type", c.type().name());
            row.put("title", c.title());
            var other = counterparts.get(c.id());
            if (other != null) {
                row.put("counterpartUsername", other.username());
                row.put("counterpartDisplayName", other.displayName());
            } else if (c.isSelfDirect()) {
                row.put("counterpartUsername", me.username());
                row.put("counterpartDisplayName", me.displayName());
                row.put("selfConversation", true);
            }
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> listUsers(User me, @Nullable JsonNode args) {
        if (!rateLimiter.tryAcquire(me, "user-search", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("User search rate exceeded.");
        }
        var query = strArg(args, "query");
        int limit = clamp(intArg(args, "limit", 20), 1, Math.min(MAX_USERS_LIMIT, UserService.MAX_INVITE_CANDIDATES));
        return userService.searchDirectory(me.tenantId(), query == null ? "" : query, "", true, limit).stream()
                .map(u -> {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("id", u.id());
                    row.put("username", u.username());
                    row.put("displayName", u.displayName());
                    return (Map<String, Object>) row;
                })
                .toList();
    }

    private Map<String, Object> sendChannelMessage(User me, @Nullable JsonNode args) {
        if (!rateLimiter.tryAcquire(me, "http-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Message send rate exceeded (30/min).");
        }
        var body = requireNonBlankStr(args, "body");
        var parentId = longArg(args, "parent_message_id");
        var channelId = longArg(args, "channel_id");
        var channelName = strArg(args, "channel_name");
        if (parentId != null) {
            if (channelId != null || (channelName != null && !channelName.isBlank())) {
                throw new PublicBadRequestException("Do not combine parent_message_id with channel_id or channel_name.");
            }
            var saved = messageService.replyInThread(parentId, me, body);
            var channel = channelService.requireById(me.tenantId(), saved.channelId());
            var parent = messageService.requireById(parentId);
            var participants = messageService.threadParticipants(parent, me);
            var mentions = mentionService.usernamesForMessage(saved.id());
            var knownMentions = mentions.isEmpty() ? java.util.Set.<String>of()
                    : mentions.stream().map(s -> s.toLowerCase(Locale.ROOT))
                            .collect(java.util.stream.Collectors.toSet());
            var dto = MessageDto.from(saved, me, markdown.render(saved.bodyMarkdown(), knownMentions),
                    List.of(), List.of(), 0L, mentions, null, null)
                    .withThreadParticipants(participants);
            wsHub.broadcast("/topic/channels/" + dto.channelId(), MessageEvent.created(dto));
            channelAlerts.alertMessage(me.tenantId(), me.id(), dto);
            linkPreviews.unfurl(me.tenantId(), dto);
            return sentChannelSummary(saved, channel, mentions);
        }

        var channel = resolveChannel(me, channelId, channelName, true);
        var posted = messageService.postWithMentions(channel, me, body);
        var saved = posted.message();
        var knownMentions = posted.mentionedUsernames().isEmpty() ? java.util.Set.<String>of()
                : posted.mentionedUsernames().stream().map(s -> s.toLowerCase(Locale.ROOT))
                        .collect(java.util.stream.Collectors.toSet());
        var dto = MessageDto.from(saved, me, markdown.render(saved.bodyMarkdown(), knownMentions),
                List.of(), List.of(), 0L, posted.mentionedUsernames(), null, null);
        wsHub.broadcast("/topic/channels/" + channel.id(), MessageEvent.created(dto));
        channelAlerts.alertMessage(me.tenantId(), me.id(), dto);
        linkPreviews.unfurl(me.tenantId(), dto);
        return sentChannelSummary(saved, channel, posted.mentionedUsernames());
    }

    private Map<String, Object> sendDirectMessage(User me, @Nullable JsonNode args) {
        if (!rateLimiter.tryAcquire(me, "dm-http-send", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Direct message send rate exceeded (30/min).");
        }
        var body = requireNonBlankStr(args, "body");
        var parentId = longArg(args, "parent_message_id");
        var conversationId = longArg(args, "conversation_id");
        var username = strArg(args, "username");
        if (parentId != null) {
            if (conversationId != null || (username != null && !username.isBlank())) {
                throw new PublicBadRequestException("Do not combine parent_message_id with conversation_id or username.");
            }
            var saved = conversationService.replyInThread(parentId, me, body);
            var conv = conversationService.requireById(me.tenantId(), saved.conversationId());
            var participants = conversationService.threadParticipants(parentId, me);
            var dto = ConversationMessageDto.from(saved, me,
                    markdown.renderInConversation(me.tenantId(), saved.bodyMarkdown()),
                    List.of(), List.of(), 0L, participants);
            wsHub.broadcast("/topic/conversations/" + dto.conversationId(), dto);
            linkPreviews.unfurl(me.tenantId(), dto);
            if (conv.isSelfDirect()) {
                conversationAlerts.alertSelf(conv, saved, me);
            } else {
                conversationAlerts.alert(conv, saved, me, participants);
            }
            return sentDmSummary(saved);
        }

        var conv = resolveConversation(me, conversationId, username, true);
        var saved = conversationService.post(conv, me, body);
        var dto = ConversationMessageDto.from(saved, me,
                markdown.renderInConversation(me.tenantId(), saved.bodyMarkdown()),
                List.of(), List.of(), 0L, List.of());
        wsHub.broadcast("/topic/conversations/" + conv.id(), dto);
        linkPreviews.unfurl(me.tenantId(), dto);
        if (conv.isSelfDirect()) {
            conversationAlerts.alertSelf(conv, saved, me);
        } else {
            conversationAlerts.alert(conv, saved, me);
        }
        return sentDmSummary(saved);
    }

    private List<Map<String, Object>> getChannelMessages(User me, @Nullable JsonNode args) {
        var channel = resolveChannel(me, longArg(args, "channel_id"), strArg(args, "channel_name"), false);
        int limit = clamp(intArg(args, "limit", DEFAULT_MESSAGES_LIMIT), 1, MAX_MESSAGES_LIMIT);
        var rows = messageService.recent(channel, me, limit);
        var replyCounts = messageService.threadReplyCounts(rows.stream().map(Message::id).toList());
        var authors = userService.findByIdMapInTenant(me.tenantId(), rows.stream().map(Message::authorId).toList());
        var out = new ArrayList<Map<String, Object>>(rows.size());
        for (var m : rows) {
            var author = authors.get(m.authorId());
            var row = new LinkedHashMap<String, Object>();
            row.put("id", m.id());
            row.put("channelId", channel.id());
            row.put("channelName", channel.name());
            row.put("authorUsername", author != null ? author.username() : "unknown");
            row.put("authorDisplayName", author != null ? author.displayName() : null);
            row.put("body", m.bodyMarkdown());
            row.put("createdAt", m.createdAt().toString());
            row.put("replyCount", replyCounts.getOrDefault(m.id(), 0L));
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> getConversationMessages(User me, @Nullable JsonNode args) {
        var conv = resolveConversation(me, longArg(args, "conversation_id"), strArg(args, "username"), false);
        int limit = clamp(intArg(args, "limit", DEFAULT_MESSAGES_LIMIT), 1, MAX_MESSAGES_LIMIT);
        var rows = conversationService.recent(conv, me, limit);
        var replyCounts = conversationService.threadReplyCounts(rows.stream().map(ConversationMessage::id).toList());
        var authors = userService.findByIdMapInTenant(me.tenantId(), rows.stream().map(ConversationMessage::authorId).toList());
        var out = new ArrayList<Map<String, Object>>(rows.size());
        for (var m : rows) {
            var author = authors.get(m.authorId());
            var row = new LinkedHashMap<String, Object>();
            row.put("id", m.id());
            row.put("conversationId", conv.id());
            row.put("authorUsername", author != null ? author.username() : "unknown");
            row.put("authorDisplayName", author != null ? author.displayName() : null);
            row.put("body", m.bodyMarkdown());
            row.put("createdAt", m.createdAt().toString());
            row.put("replyCount", replyCounts.getOrDefault(m.id(), 0L));
            out.add(row);
        }
        return out;
    }

    private Map<String, Object> searchMessages(User me, @Nullable JsonNode args) {
        if (!rateLimiter.tryAcquire(me, "search", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Search rate exceeded.");
        }
        var query = requireNonBlankStr(args, "query");
        int limit = clamp(intArg(args, "limit", 20), 1, 50);
        var channelId = longArg(args, "channel_id");
        var conversationId = longArg(args, "conversation_id");
        if (channelId != null && conversationId != null) {
            throw new PublicBadRequestException("Provide at most one of channel_id or conversation_id.");
        }
        Channel channel = channelId != null ? channelService.requireById(me.tenantId(), channelId) : null;
        Conversation conversation = conversationId != null ? conversationService.requireById(me.tenantId(), conversationId) : null;
        var kind = channel != null
                ? SearchService.ScopeKind.CHANNEL
                : (conversation != null ? SearchService.ScopeKind.CONVERSATION : SearchService.ScopeKind.ACCESSIBLE);
        // MCP never uses ScopeKind.EVERYWHERE; pass false explicitly so API keys never elevate.
        var page = searchService.searchPage(me, false, query, kind, channel, conversation, 0, limit);
        var authorIds = new HashSet<Long>();
        var chanIds = new HashSet<Long>();
        for (var hit : page.hits()) {
            switch (hit) {
                case SearchService.SearchHit.ChannelHit ch -> {
                    authorIds.add(ch.message().authorId());
                    chanIds.add(ch.message().channelId());
                }
                case SearchService.SearchHit.ConversationHit dm -> authorIds.add(dm.message().authorId());
            }
        }
        var authors = userService.findByIdMapInTenant(me.tenantId(), authorIds);
        var chans = new LinkedHashMap<Long, Channel>();
        for (var cid : chanIds) {
            try { chans.put(cid, channelService.requireById(me.tenantId(), cid)); } catch (ResourceNotFoundException ignored) {}
        }
        var hits = new ArrayList<Map<String, Object>>(page.hits().size());
        for (var hit : page.hits()) {
            var row = new LinkedHashMap<String, Object>();
            switch (hit) {
                case SearchService.SearchHit.ChannelHit ch -> {
                    var m = ch.message();
                    var author = authors.get(m.authorId());
                    var c = chans.get(m.channelId());
                    row.put("kind", "channel");
                    row.put("messageId", m.id());
                    row.put("channelId", m.channelId());
                    row.put("channelName", c != null ? c.name() : "");
                    row.put("authorUsername", author != null ? author.username() : "unknown");
                    row.put("body", m.bodyMarkdown());
                    row.put("createdAt", m.createdAt().toString());
                }
                case SearchService.SearchHit.ConversationHit dm -> {
                    var m = dm.message();
                    var author = authors.get(m.authorId());
                    row.put("kind", "conversation");
                    row.put("messageId", m.id());
                    row.put("conversationId", m.conversationId());
                    row.put("authorUsername", author != null ? author.username() : "unknown");
                    row.put("body", m.bodyMarkdown());
                    row.put("createdAt", m.createdAt().toString());
                }
            }
            hits.add(row);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("total", page.total());
        out.put("hits", hits);
        return out;
    }

    private Map<String, Object> addReaction(User me, @Nullable JsonNode args) {
        if (!rateLimiter.tryAcquire(me, "reaction-toggle", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Reaction rate exceeded.");
        }
        var messageId = longArg(args, "message_id");
        if (messageId == null) {
            throw new PublicBadRequestException("message_id is required.");
        }
        var emoji = requireNonBlankStr(args, "emoji").trim();
        var message = reactionService.addReaction(messageId, me, emoji);
        var author = userService.findByIdMapInTenant(me.tenantId(), List.of(message.authorId()))
                .getOrDefault(message.authorId(), me);
        var attachments = attachmentService.findForMessage(message.id()).stream()
                .map(AttachmentDto::from).toList();
        var reactions = reactionService.groupingsFor(message.id(), me);
        long replyCount = message.isThreadReply() ? 0L : messageService.threadReplyCount(message.id());
        var dto = linkPreviews.decorate(me.tenantId(), MessageDto.from(message, author,
                markdown.render(me.tenantId(), message.bodyMarkdown()),
                attachments, reactions, replyCount, List.of(), pollService.pollFor(message.id(), me), null));
        wsHub.broadcast("/topic/channels/" + dto.channelId(), MessageEvent.updated(dto));
        var out = new LinkedHashMap<String, Object>();
        out.put("messageId", message.id());
        out.put("channelId", dto.channelId());
        out.put("emoji", emoji);
        return out;
    }

    private Channel resolveChannel(User me, @Nullable Long channelId, @Nullable String channelName, boolean requireWrite) {
        boolean hasName = channelName != null && !channelName.isBlank();
        if (channelId != null && hasName) {
            throw new PublicBadRequestException("Provide either channel_id or channel_name, not both.");
        }
        if (channelId != null) {
            return channelService.requireById(me.tenantId(), channelId);
        }
        if (!hasName) {
            throw new PublicBadRequestException("Provide either channel_id or channel_name.");
        }
        var clean = channelName.trim();
        if (clean.startsWith("#")) clean = clean.substring(1).trim();
        var needle = clean.toLowerCase(Locale.ROOT);
        for (var ch : channelService.listForUser(me)) {
            if (ch.slug().equalsIgnoreCase(needle) || ch.name().equalsIgnoreCase(needle)) {
                return ch;
            }
        }
        if (!requireWrite) {
            for (var ch : channelService.listPublic(me.tenantId())) {
                if (ch.slug().equalsIgnoreCase(needle) || ch.name().equalsIgnoreCase(needle)) {
                    return ch;
                }
            }
        }
        throw new ResourceNotFoundException("Channel not found (or not joined): " + clean);
    }

    private Conversation resolveConversation(User me, @Nullable Long conversationId,
                                             @Nullable String username, boolean createIfDirect) {
        boolean hasUser = username != null && !username.isBlank();
        if (conversationId != null && hasUser) {
            throw new PublicBadRequestException("Provide either conversation_id or username, not both.");
        }
        if (conversationId != null) {
            return conversationService.requireById(me.tenantId(), conversationId);
        }
        if (!hasUser) {
            throw new PublicBadRequestException("Provide either conversation_id or username.");
        }
        var clean = username.trim();
        if (clean.startsWith("@")) clean = clean.substring(1).trim();
        var target = clean.equalsIgnoreCase(me.username())
                ? me
                : userService.requireByUsername(me.tenantId(), clean);
        if (createIfDirect) {
            return conversationService.directBetween(me, target);
        }
        var convs = conversationService.listForUser(me);
        var directIds = convs.stream()
                .filter(c -> c.type() == ConversationType.DIRECT)
                .map(Conversation::id)
                .toList();
        var counterparts = conversationService.counterpartsFor(directIds, me);
        boolean selfDm = target.id().equals(me.id());
        for (var c : convs) {
            if (c.type() != ConversationType.DIRECT) continue;
            if (selfDm && c.isSelfDirect()) return c;
            var other = counterparts.get(c.id());
            if (!selfDm && other != null && other.userId().equals(target.id())) return c;
        }
        throw new ResourceNotFoundException("No direct conversation with @" + target.username() + " yet.");
    }

    private static Map<String, Object> channelSummary(Channel ch, boolean joined) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", ch.id());
        row.put("name", ch.name());
        row.put("slug", ch.slug());
        row.put("type", ch.type() == ChannelType.PRIVATE ? "PRIVATE" : "PUBLIC");
        row.put("description", ch.description());
        row.put("archived", ch.isArchived());
        row.put("joined", joined);
        return row;
    }

    private static Map<String, Object> sentChannelSummary(Message saved, Channel channel, List<String> mentions) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", saved.id());
        out.put("channelId", channel.id());
        out.put("channelName", channel.name());
        if (saved.parentId() != null) {
            out.put("parentMessageId", saved.parentId());
        }
        out.put("createdAt", saved.createdAt().toString());
        out.put("mentions", mentions);
        return out;
    }

    private static Map<String, Object> sentDmSummary(ConversationMessage saved) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", saved.id());
        out.put("conversationId", saved.conversationId());
        if (saved.parentId() != null) {
            out.put("parentMessageId", saved.parentId());
        }
        out.put("createdAt", saved.createdAt().toString());
        return out;
    }

    private static @Nullable String strArg(@Nullable JsonNode args, String field) {
        if (args == null || !args.isObject()) return null;
        var n = args.get(field);
        if (n == null || n.isNull()) return null;
        if (!n.isString()) {
            throw new PublicBadRequestException(field + " must be a string.");
        }
        return n.getStringValue();
    }

    private static String requireNonBlankStr(@Nullable JsonNode args, String field) {
        var val = strArg(args, field);
        if (val == null || val.isBlank()) {
            throw new PublicBadRequestException(field + " is required and must not be blank.");
        }
        return val;
    }

    private static @Nullable Long longArg(@Nullable JsonNode args, String field) {
        if (args == null || !args.isObject()) return null;
        var n = args.get(field);
        if (n == null || n.isNull()) return null;
        if (n.isNumber()) {
            Number num = n.getNumberValue();
            if (num instanceof Double || num instanceof Float) {
                throw new PublicBadRequestException(field + " must be an integer.");
            }
            if (num instanceof java.math.BigDecimal bd) {
                try { return bd.longValueExact(); }
                catch (ArithmeticException e) { throw new PublicBadRequestException(field + " must be a 64-bit integer."); }
            }
            if (num instanceof java.math.BigInteger bi) {
                try { return bi.longValueExact(); }
                catch (ArithmeticException e) { throw new PublicBadRequestException(field + " must be a 64-bit integer."); }
            }
            return num.longValue();
        }
        if (n.isString()) {
            try { return Long.parseLong(n.getStringValue().trim()); }
            catch (NumberFormatException e) { throw new PublicBadRequestException(field + " must be an integer."); }
        }
        throw new PublicBadRequestException(field + " must be an integer.");
    }

    private static int intArg(@Nullable JsonNode args, String field, int fallback) {
        var v = longArg(args, field);
        return v == null ? fallback : (int) Math.min(Integer.MAX_VALUE, Math.max(Integer.MIN_VALUE, v));
    }

    private static boolean boolArg(@Nullable JsonNode args, String field, boolean fallback) {
        if (args == null || !args.isObject()) return fallback;
        var n = args.get(field);
        if (n == null || n.isNull()) return fallback;
        if (!n.isBoolean()) {
            throw new PublicBadRequestException(field + " must be a boolean.");
        }
        return n.getBooleanValue();
    }

    private static int clamp(int value, int min, int max) {
        return Math.min(Math.max(value, min), max);
    }

    private static List<Map<String, Object>> buildDefinitions() {
        return List.of(
                McpProtocol.toolDef("whoami",
                        "Return the authenticated user's profile and active workspace (id, username, displayName, email, tenantSlug, tenantName).",
                        Map.of(), List.of(), true),
                McpProtocol.toolDef("list_channels",
                        "List channels the authenticated user belongs to (and optionally unjoined public channels).",
                        Map.of("include_public", Map.of("type", "boolean",
                                "description", "When true, also include public channels the user has not joined yet.")),
                        List.of(), true),
                McpProtocol.toolDef("list_conversations",
                        "List the authenticated user's direct message (1:1 / self) and group conversations.",
                        Map.of(), List.of(), true),
                McpProtocol.toolDef("list_users",
                        "Search workspace users by username to find who to @mention or DM.",
                        Map.of("query", Map.of("type", "string", "description", "Optional username filter (empty lists recent users)."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Maximum users to return (default 20).")),
                        List.of(), true),
                McpProtocol.toolDef("send_channel_message",
                        "Post a Markdown message to a channel (or reply in a channel thread). Supports @username mentions and triggers live notifications.",
                        Map.of("channel_id", Map.of("type", "integer", "description", "Target channel ID (provide channel_id or channel_name unless replying via parent_message_id)."),
                                "channel_name", Map.of("type", "string", "description", "Target channel name or slug (e.g. 'general' or '#deployments')."),
                                "body", Map.of("type", "string", "description", "Markdown message body (1..8000 characters)."),
                                "parent_message_id", Map.of("type", "integer", "description", "Optional parent message ID to post as a thread reply.")),
                        List.of("body"), false),
                McpProtocol.toolDef("send_direct_message",
                        "Send a direct message to a user (by username, including yourself to notify the key owner when a task finishes) or to an existing conversation_id.",
                        Map.of("username", Map.of("type", "string", "description", "Recipient username (auto-opens or reuses the 1:1 DM; pass your own username to notify yourself)."),
                                "conversation_id", Map.of("type", "integer", "description", "Existing direct or group conversation ID."),
                                "body", Map.of("type", "string", "description", "Markdown message body (1..8000 characters)."),
                                "parent_message_id", Map.of("type", "integer", "description", "Optional parent DM message ID to post as a thread reply.")),
                        List.of("body"), false),
                McpProtocol.toolDef("get_channel_messages",
                        "Read recent messages from a channel (newest 1..50 messages).",
                        Map.of("channel_id", Map.of("type", "integer", "description", "Channel ID."),
                                "channel_name", Map.of("type", "string", "description", "Channel name or slug."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Number of messages to fetch (default 20, max 50).")),
                        List.of(), true),
                McpProtocol.toolDef("get_conversation_messages",
                        "Read recent messages from a direct or group conversation (by conversation_id or counterpart username).",
                        Map.of("conversation_id", Map.of("type", "integer", "description", "Conversation ID."),
                                "username", Map.of("type", "string", "description", "Counterpart username for a 1:1 DM."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Number of messages to fetch (default 20, max 50).")),
                        List.of(), true),
                McpProtocol.toolDef("search_messages",
                        "Full-text search across channels and conversations the authenticated user can read.",
                        Map.of("query", Map.of("type", "string", "description", "Search query (supports from:user, @user, in:#channel, and free text)."),
                                "channel_id", Map.of("type", "integer", "description", "Optional channel ID to restrict search to."),
                                "conversation_id", Map.of("type", "integer", "description", "Optional conversation ID to restrict search to."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Max results (default 20, max 50).")),
                        List.of("query"), true),
                McpProtocol.toolDef("add_reaction",
                        "Add an emoji reaction (e.g. '✅', '🚀', '👍') to a channel message.",
                        Map.of("message_id", Map.of("type", "integer", "description", "Channel message ID."),
                                "emoji", Map.of("type", "string", "description", "Emoji glyph to react with.")),
                        List.of("message_id", "emoji"), false)
        );
    }
}
