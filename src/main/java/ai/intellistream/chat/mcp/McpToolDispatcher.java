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
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.ChannelAlertPublisher;
import ai.intellistream.chat.web.ConversationAlertPublisher;
import ai.intellistream.chat.web.LinkPreviews;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tool registry and execution layer for the IntelliStream Chat MCP server.
 *
 * <p>Every tool executes as the authenticated user (resolved from the API key or Keycloak JWT)
 * through the same service-layer authorization, rate-limiting, live WebSocket broadcast, and
 * unread-alert pipelines as the browser and REST API.
 */
@Component
public class McpToolDispatcher {

    private static final int MAX_MESSAGES_LIMIT = 50;
    private static final int DEFAULT_MESSAGES_LIMIT = 20;
    private static final int MAX_USERS_LIMIT = 50;

    private final ChannelService channelService;
    private final MessageService messageService;
    private final ConversationService conversationService;
    private final SearchService searchService;
    private final UserService userService;
    private final ReactionService reactionService;
    private final AttachmentService attachmentService;
    private final PollService pollService;
    private final MarkdownRenderer markdown;
    private final SimpMessagingTemplate broker;
    private final ChannelAlertPublisher channelAlerts;
    private final ConversationAlertPublisher conversationAlerts;
    private final LinkPreviews linkPreviews;
    private final RateLimiter rateLimiter;
    private final ObjectMapper mapper = McpProtocol.WIRE_MAPPER;

    private final List<Map<String, Object>> toolDefinitions;

    public McpToolDispatcher(ChannelService channelService,
                             MessageService messageService,
                             ConversationService conversationService,
                             SearchService searchService,
                             UserService userService,
                             ReactionService reactionService,
                             AttachmentService attachmentService,
                             PollService pollService,
                             MarkdownRenderer markdown,
                             SimpMessagingTemplate broker,
                             ChannelAlertPublisher channelAlerts,
                             ConversationAlertPublisher conversationAlerts,
                             LinkPreviews linkPreviews,
                             RateLimiter rateLimiter) {
        this.channelService = channelService;
        this.messageService = messageService;
        this.conversationService = conversationService;
        this.searchService = searchService;
        this.userService = userService;
        this.reactionService = reactionService;
        this.attachmentService = attachmentService;
        this.pollService = pollService;
        this.markdown = markdown;
        this.broker = broker;
        this.channelAlerts = channelAlerts;
        this.conversationAlerts = conversationAlerts;
        this.linkPreviews = linkPreviews;
        this.rateLimiter = rateLimiter;
        this.toolDefinitions = buildDefinitions();
    }

    public List<Map<String, Object>> definitions() {
        return toolDefinitions;
    }

    public Map<String, Object> call(User me, String toolName, JsonNode args) {
        return switch (toolName) {
            case "whoami" -> McpProtocol.toolJsonResult(mapper, whoami(me));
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

    // ------------------------------------------------------------------ tool implementations

    private Map<String, Object> whoami(User me) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", me.getId());
        out.put("username", me.getUsername());
        out.put("displayName", me.getDisplayName());
        out.put("email", me.getEmail());
        return out;
    }

    private List<Map<String, Object>> listChannels(User me, JsonNode args) {
        boolean includePublic = boolArg(args, "include_public", false);
        var joined = channelService.listForUser(me);
        var seen = new java.util.HashSet<Long>();
        var out = new ArrayList<Map<String, Object>>();
        for (var ch : joined) {
            seen.add(ch.getId());
            out.add(channelSummary(ch, true));
        }
        if (includePublic) {
            for (var ch : channelService.listPublic()) {
                if (seen.add(ch.getId())) {
                    out.add(channelSummary(ch, false));
                }
            }
        }
        return out;
    }

    private List<Map<String, Object>> listConversations(User me) {
        var convs = conversationService.listForUser(me);
        var directIds = convs.stream()
                .filter(c -> c.getType() == ConversationType.DIRECT)
                .map(Conversation::getId)
                .toList();
        var counterparts = conversationService.counterpartUsersFor(directIds, me);
        var out = new ArrayList<Map<String, Object>>(convs.size());
        for (var c : convs) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", c.getId());
            row.put("type", c.getType().name());
            row.put("title", c.getTitle());
            var other = counterparts.get(c.getId());
            if (other != null) {
                row.put("counterpartUsername", other.getUsername());
                row.put("counterpartDisplayName", other.getDisplayName());
            } else if (c.isSelfDirect()) {
                row.put("counterpartUsername", me.getUsername());
                row.put("counterpartDisplayName", me.getDisplayName());
                row.put("selfConversation", true);
            }
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> listUsers(User me, JsonNode args) {
        if (!rateLimiter.tryAcquire(me.getUsername(), "user-search", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("User search rate exceeded.");
        }
        var query = strArg(args, "query");
        int limit = clamp(intArg(args, "limit", 20), 1, Math.min(MAX_USERS_LIMIT, UserService.MAX_INVITE_CANDIDATES));
        return userService.searchDirectory(query == null ? "" : query, "", true, limit).stream()
                .map(u -> {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("id", u.getId());
                    row.put("username", u.getUsername());
                    row.put("displayName", u.getDisplayName());
                    return (Map<String, Object>) row;
                })
                .toList();
    }

    private Map<String, Object> sendChannelMessage(User me, JsonNode args) {
        if (!rateLimiter.tryAcquire(me.getUsername(), "http-send", 30, Duration.ofMinutes(1))) {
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
            var participants = messageService.threadParticipants(saved.getParent(), me);
            var dto = MessageDto.from(saved, markdown.render(saved.getBodyMarkdown()))
                    .withThreadParticipants(participants);
            broker.convertAndSend("/topic/channels/" + dto.channelId(), MessageEvent.created(dto));
            if (channelAlerts != null) channelAlerts.alertMessage(dto);
            linkPreviews.unfurl(dto);
            return sentChannelSummary(saved, saved.getChannel(), List.of());
        }

        var channel = resolveChannel(me, channelId, channelName, true);
        var posted = messageService.postWithMentions(channel, me, body);
        var saved = posted.message();
        var dto = MessageDto.from(saved, markdown.render(saved.getBodyMarkdown()),
                List.of(), List.of(), 0L, posted.mentionedUsernames(), null);
        broker.convertAndSend("/topic/channels/" + channel.getId(), MessageEvent.created(dto));
        if (channelAlerts != null) channelAlerts.alertMessage(dto);
        linkPreviews.unfurl(dto);
        return sentChannelSummary(saved, channel, posted.mentionedUsernames());
    }

    private Map<String, Object> sendDirectMessage(User me, JsonNode args) {
        if (!rateLimiter.tryAcquire(me.getUsername(), "dm-http-send", 30, Duration.ofMinutes(1))) {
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
            var participants = conversationService.threadParticipants(parentId, me);
            var dto = ConversationMessageDto.from(saved, markdown.renderInConversation(saved.getBodyMarkdown()),
                    List.of(), List.of(), 0L, participants);
            broker.convertAndSend("/topic/conversations/" + dto.conversationId(), dto);
            linkPreviews.unfurl(dto);
            if (saved.getConversation().isSelfDirect()) {
                conversationAlerts.alertSelf(saved.getConversation(), saved);
            } else {
                conversationAlerts.alert(saved.getConversation(), saved, participants);
            }
            return sentDmSummary(saved);
        }

        var conv = resolveConversation(me, conversationId, username, true);
        var saved = conversationService.post(conv, me, body);
        var dto = ConversationMessageDto.from(saved, markdown.renderInConversation(saved.getBodyMarkdown()));
        broker.convertAndSend("/topic/conversations/" + conv.getId(), dto);
        linkPreviews.unfurl(dto);
        if (conv.isSelfDirect()) {
            conversationAlerts.alertSelf(conv, saved);
        } else {
            conversationAlerts.alert(conv, saved);
        }
        return sentDmSummary(saved);
    }

    private List<Map<String, Object>> getChannelMessages(User me, JsonNode args) {
        var channel = resolveChannel(me, longArg(args, "channel_id"), strArg(args, "channel_name"), false);
        int limit = clamp(intArg(args, "limit", DEFAULT_MESSAGES_LIMIT), 1, MAX_MESSAGES_LIMIT);
        var rows = messageService.recent(channel, me, limit);
        var replyCounts = messageService.threadReplyCounts(rows);
        var out = new ArrayList<Map<String, Object>>(rows.size());
        for (var m : rows) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", m.getId());
            row.put("channelId", channel.getId());
            row.put("channelName", channel.getName());
            row.put("authorUsername", m.getAuthor().getUsername());
            row.put("authorDisplayName", m.getAuthor().getDisplayName());
            row.put("body", m.getBodyMarkdown());
            row.put("createdAt", m.getCreatedAt().toString());
            row.put("replyCount", replyCounts.getOrDefault(m.getId(), 0L));
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> getConversationMessages(User me, JsonNode args) {
        var conv = resolveConversation(me, longArg(args, "conversation_id"), strArg(args, "username"), false);
        int limit = clamp(intArg(args, "limit", DEFAULT_MESSAGES_LIMIT), 1, MAX_MESSAGES_LIMIT);
        var rows = conversationService.recent(conv, me, limit);
        var replyCounts = conversationService.threadReplyCounts(rows);
        var out = new ArrayList<Map<String, Object>>(rows.size());
        for (var m : rows) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", m.getId());
            row.put("conversationId", conv.getId());
            row.put("authorUsername", m.getAuthor().getUsername());
            row.put("authorDisplayName", m.getAuthor().getDisplayName());
            row.put("body", m.getBodyMarkdown());
            row.put("createdAt", m.getCreatedAt().toString());
            row.put("replyCount", replyCounts.getOrDefault(m.getId(), 0L));
            out.add(row);
        }
        return out;
    }

    private Map<String, Object> searchMessages(User me, JsonNode args) {
        if (!rateLimiter.tryAcquire(me.getUsername(), "search", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Search rate exceeded.");
        }
        var query = requireNonBlankStr(args, "query");
        int limit = clamp(intArg(args, "limit", 20), 1, 50);
        var channelId = longArg(args, "channel_id");
        var conversationId = longArg(args, "conversation_id");
        if (channelId != null && conversationId != null) {
            throw new PublicBadRequestException("Provide at most one of channel_id or conversation_id.");
        }
        Channel channel = channelId != null ? channelService.requireById(channelId) : null;
        Conversation conversation = conversationId != null ? conversationService.requireById(conversationId) : null;
        var kind = channel != null
                ? SearchService.ScopeKind.CHANNEL
                : (conversation != null ? SearchService.ScopeKind.CONVERSATION : SearchService.ScopeKind.ACCESSIBLE);
        var page = searchService.searchPage(me, query, kind, channel, conversation, 0, limit);
        var hits = new ArrayList<Map<String, Object>>(page.hits().size());
        for (var hit : page.hits()) {
            var row = new LinkedHashMap<String, Object>();
            switch (hit) {
                case SearchService.SearchHit.ChannelHit ch -> {
                    var m = ch.message();
                    row.put("kind", "channel");
                    row.put("messageId", m.getId());
                    row.put("channelId", m.getChannel().getId());
                    row.put("channelName", m.getChannel().getName());
                    row.put("authorUsername", m.getAuthor().getUsername());
                    row.put("body", m.getBodyMarkdown());
                    row.put("createdAt", m.getCreatedAt().toString());
                }
                case SearchService.SearchHit.ConversationHit dm -> {
                    var m = dm.message();
                    row.put("kind", "conversation");
                    row.put("messageId", m.getId());
                    row.put("conversationId", m.getConversation().getId());
                    row.put("authorUsername", m.getAuthor().getUsername());
                    row.put("body", m.getBodyMarkdown());
                    row.put("createdAt", m.getCreatedAt().toString());
                }
            }
            hits.add(row);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("total", page.total());
        out.put("hits", hits);
        return out;
    }

    private Map<String, Object> addReaction(User me, JsonNode args) {
        if (!rateLimiter.tryAcquire(me.getUsername(), "reaction-toggle", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Reaction rate exceeded.");
        }
        var messageId = longArg(args, "message_id");
        if (messageId == null) {
            throw new PublicBadRequestException("message_id is required.");
        }
        var emoji = requireNonBlankStr(args, "emoji").trim();
        var message = reactionService.addReaction(messageId, me, emoji);
        var attachments = attachmentService.findForMessage(message);
        var reactions = reactionService.groupingsFor(message, me);
        var dto = linkPreviews.decorate(MessageDto.from(message, markdown.render(message.getBodyMarkdown()),
                attachments, reactions, 0, List.of(), pollService.pollFor(message, me)));
        broker.convertAndSend("/topic/channels/" + dto.channelId(), MessageEvent.updated(dto));
        var out = new LinkedHashMap<String, Object>();
        out.put("messageId", message.getId());
        out.put("channelId", dto.channelId());
        out.put("emoji", emoji);
        return out;
    }

    // ------------------------------------------------------------------ resolution & helpers

    private Channel resolveChannel(User me, Long channelId, String channelName, boolean requireWrite) {
        boolean hasName = channelName != null && !channelName.isBlank();
        if (channelId != null && hasName) {
            throw new PublicBadRequestException("Provide either channel_id or channel_name, not both.");
        }
        if (channelId != null) {
            return channelService.requireById(channelId);
        }
        if (!hasName) {
            throw new PublicBadRequestException("Provide either channel_id or channel_name.");
        }
        var clean = channelName.trim();
        if (clean.startsWith("#")) clean = clean.substring(1).trim();
        var needle = clean.toLowerCase(Locale.ROOT);
        for (var ch : channelService.listForUser(me)) {
            if (ch.getSlug().equalsIgnoreCase(needle) || ch.getName().equalsIgnoreCase(needle)) {
                return ch;
            }
        }
        if (!requireWrite) {
            for (var ch : channelService.listPublic()) {
                if (ch.getSlug().equalsIgnoreCase(needle) || ch.getName().equalsIgnoreCase(needle)) {
                    return ch;
                }
            }
        }
        throw new ResourceNotFoundException("Channel not found (or not joined): " + clean);
    }

    private Conversation resolveConversation(User me, Long conversationId, String username, boolean createIfDirect) {
        boolean hasUser = username != null && !username.isBlank();
        if (conversationId != null && hasUser) {
            throw new PublicBadRequestException("Provide either conversation_id or username, not both.");
        }
        if (conversationId != null) {
            return conversationService.requireById(conversationId);
        }
        if (!hasUser) {
            throw new PublicBadRequestException("Provide either conversation_id or username.");
        }
        var clean = username.trim();
        if (clean.startsWith("@")) clean = clean.substring(1).trim();
        var target = clean.equalsIgnoreCase(me.getUsername())
                ? me
                : userService.requireByUsername(clean);
        if (createIfDirect) {
            return conversationService.directBetween(me, target);
        }
        var convs = conversationService.listForUser(me);
        var directIds = convs.stream()
                .filter(c -> c.getType() == ConversationType.DIRECT)
                .map(Conversation::getId)
                .toList();
        var counterparts = conversationService.counterpartUsersFor(directIds, me);
        boolean selfDm = target.getId().equals(me.getId());
        for (var c : convs) {
            if (c.getType() != ConversationType.DIRECT) continue;
            if (selfDm && c.isSelfDirect()) return c;
            var other = counterparts.get(c.getId());
            if (!selfDm && other != null && other.getId().equals(target.getId())) return c;
        }
        throw new ResourceNotFoundException("No direct conversation with @" + target.getUsername() + " yet.");
    }

    private static Map<String, Object> channelSummary(Channel ch, boolean joined) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", ch.getId());
        row.put("name", ch.getName());
        row.put("slug", ch.getSlug());
        row.put("type", ch.getType() == ChannelType.PRIVATE ? "PRIVATE" : "PUBLIC");
        row.put("description", ch.getDescription());
        row.put("archived", ch.isArchived());
        row.put("joined", joined);
        return row;
    }

    private static Map<String, Object> sentChannelSummary(ai.intellistream.chat.domain.Message saved,
                                                          Channel channel,
                                                          List<String> mentions) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", saved.getId());
        out.put("channelId", channel.getId());
        out.put("channelName", channel.getName());
        if (saved.getParent() != null) {
            out.put("parentMessageId", saved.getParent().getId());
        }
        out.put("createdAt", saved.getCreatedAt().toString());
        out.put("mentions", mentions);
        return out;
    }

    private static Map<String, Object> sentDmSummary(ai.intellistream.chat.domain.ConversationMessage saved) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", saved.getId());
        out.put("conversationId", saved.getConversation().getId());
        if (saved.getParent() != null) {
            out.put("parentMessageId", saved.getParent().getId());
        }
        out.put("createdAt", saved.getCreatedAt().toString());
        return out;
    }

    private static String strArg(JsonNode args, String field) {
        if (args == null || !args.has(field) || args.get(field).isNull()) return null;
        var n = args.get(field);
        if (!n.isString()) {
            throw new PublicBadRequestException(field + " must be a string.");
        }
        return n.asString();
    }

    private static String requireNonBlankStr(JsonNode args, String field) {
        var val = strArg(args, field);
        if (val == null || val.isBlank()) {
            throw new PublicBadRequestException(field + " is required and must not be blank.");
        }
        return val;
    }

    private static Long longArg(JsonNode args, String field) {
        if (args == null || !args.has(field) || args.get(field).isNull()) return null;
        var n = args.get(field);
        if (n.isIntegralNumber()) {
            if (!n.canConvertToLong()) {
                throw new PublicBadRequestException(field + " must be a 64-bit integer.");
            }
            return n.longValue();
        }
        if (n.isString()) {
            try { return Long.parseLong(n.asString().trim()); }
            catch (NumberFormatException e) { throw new PublicBadRequestException(field + " must be an integer."); }
        }
        throw new PublicBadRequestException(field + " must be an integer.");
    }

    private static int intArg(JsonNode args, String field, int fallback) {
        var v = longArg(args, field);
        return v == null ? fallback : (int) Math.min(Integer.MAX_VALUE, Math.max(Integer.MIN_VALUE, v));
    }

    private static boolean boolArg(JsonNode args, String field, boolean fallback) {
        if (args == null || !args.has(field) || args.get(field).isNull()) return fallback;
        var n = args.get(field);
        if (!n.isBoolean()) {
            throw new PublicBadRequestException(field + " must be a boolean.");
        }
        return n.booleanValue();
    }

    private static int clamp(int value, int min, int max) {
        return Math.min(Math.max(value, min), max);
    }

    // ------------------------------------------------------------------ JSON Schemas

    private static List<Map<String, Object>> buildDefinitions() {
        return List.of(
                McpProtocol.toolDef(
                        "whoami",
                        "Return the authenticated user's profile (id, username, displayName, email).",
                        Map.of(),
                        List.of(),
                        true),
                McpProtocol.toolDef(
                        "list_channels",
                        "List channels the authenticated user belongs to (and optionally unjoined public channels).",
                        Map.of("include_public", Map.of(
                                "type", "boolean",
                                "description", "When true, also include public channels the user has not joined yet.")),
                        List.of(),
                        true),
                McpProtocol.toolDef(
                        "list_conversations",
                        "List the authenticated user's direct message (1:1 / self) and group conversations.",
                        Map.of(),
                        List.of(),
                        true),
                McpProtocol.toolDef(
                        "list_users",
                        "Search workspace users by username to find who to @mention or DM.",
                        Map.of(
                                "query", Map.of("type", "string", "description", "Optional username filter (empty lists recent users)."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Maximum users to return (default 20).")),
                        List.of(),
                        true),
                McpProtocol.toolDef(
                        "send_channel_message",
                        "Post a Markdown message to a channel (or reply in a channel thread). Supports @username mentions and triggers live notifications.",
                        Map.of(
                                "channel_id", Map.of("type", "integer", "description", "Target channel ID (provide channel_id or channel_name unless replying via parent_message_id)."),
                                "channel_name", Map.of("type", "string", "description", "Target channel name or slug (e.g. 'general' or '#deployments')."),
                                "body", Map.of("type", "string", "description", "Markdown message body (1..8000 characters)."),
                                "parent_message_id", Map.of("type", "integer", "description", "Optional parent message ID to post as a thread reply.")),
                        List.of("body"),
                        false),
                McpProtocol.toolDef(
                        "send_direct_message",
                        "Send a direct message to a user (by username, including yourself to notify the key owner when a task finishes) or to an existing conversation_id.",
                        Map.of(
                                "username", Map.of("type", "string", "description", "Recipient username (auto-opens or reuses the 1:1 DM; pass your own username to notify yourself)."),
                                "conversation_id", Map.of("type", "integer", "description", "Existing direct or group conversation ID."),
                                "body", Map.of("type", "string", "description", "Markdown message body (1..8000 characters)."),
                                "parent_message_id", Map.of("type", "integer", "description", "Optional parent DM message ID to post as a thread reply.")),
                        List.of("body"),
                        false),
                McpProtocol.toolDef(
                        "get_channel_messages",
                        "Read recent messages from a channel (newest 1..50 messages).",
                        Map.of(
                                "channel_id", Map.of("type", "integer", "description", "Channel ID."),
                                "channel_name", Map.of("type", "string", "description", "Channel name or slug."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Number of messages to fetch (default 20, max 50).")),
                        List.of(),
                        true),
                McpProtocol.toolDef(
                        "get_conversation_messages",
                        "Read recent messages from a direct or group conversation (by conversation_id or counterpart username).",
                        Map.of(
                                "conversation_id", Map.of("type", "integer", "description", "Conversation ID."),
                                "username", Map.of("type", "string", "description", "Counterpart username for a 1:1 DM."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Number of messages to fetch (default 20, max 50).")),
                        List.of(),
                        true),
                McpProtocol.toolDef(
                        "search_messages",
                        "Full-text search across channels and conversations the authenticated user can read.",
                        Map.of(
                                "query", Map.of("type", "string", "description", "Search query (supports from:user, @user, in:#channel, and free text)."),
                                "channel_id", Map.of("type", "integer", "description", "Optional channel ID to restrict search to."),
                                "conversation_id", Map.of("type", "integer", "description", "Optional conversation ID to restrict search to."),
                                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 50, "description", "Max results (default 20, max 50).")),
                        List.of("query"),
                        true),
                McpProtocol.toolDef(
                        "add_reaction",
                        "Add an emoji reaction (e.g. '✅', '🚀', '👍') to a channel message.",
                        Map.of(
                                "message_id", Map.of("type", "integer", "description", "Channel message ID."),
                                "emoji", Map.of("type", "string", "description", "Emoji glyph to react with.")),
                        List.of("message_id", "emoji"),
                        false)
        );
    }
}
