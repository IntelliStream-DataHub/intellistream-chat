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

package ai.intellistream.chat.service;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.PublicBadRequestException;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Full-text search over embedded Lucene across channels and conversations, enforcing membership
 * ACLs inside the Lucene filter clause.
 */
@Singleton
public class SearchService {

    static final int MAX_PAGE_SIZE = 100;
    public static final int DEFAULT_PAGE_SIZE = 20;
    private static final String FROM_PREFIX = "from:";
    private static final String IN_PREFIX = "in:";
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9._-]+");

    private final MessageRepository messageRepository;
    private final ChannelMemberRepository memberRepository;
    private final ChannelRepository channelRepository;
    private final ChannelService channelService;
    private final MessageIndexService messageIndex;
    private final ConversationMessageRepository conversationMessageRepository;
    private final ConversationMemberRepository conversationMemberRepository;
    private final ConversationService conversationService;

    public SearchService(MessageRepository messageRepository,
                         ChannelMemberRepository memberRepository,
                         ChannelRepository channelRepository,
                         ChannelService channelService,
                         MessageIndexService messageIndex,
                         ConversationMessageRepository conversationMessageRepository,
                         ConversationMemberRepository conversationMemberRepository,
                         ConversationService conversationService) {
        this.messageRepository = messageRepository;
        this.memberRepository = memberRepository;
        this.channelRepository = channelRepository;
        this.channelService = channelService;
        this.messageIndex = messageIndex;
        this.conversationMessageRepository = conversationMessageRepository;
        this.conversationMemberRepository = conversationMemberRepository;
        this.conversationService = conversationService;
    }

    public sealed interface SearchHit {
        record ChannelHit(Message message, boolean joined) implements SearchHit {}
        record ConversationHit(ConversationMessage message) implements SearchHit {}
    }

    public enum ScopeKind { CHANNEL, CONVERSATION, ACCESSIBLE, EVERYWHERE }

    public record ResultPage(List<SearchHit> hits, long total, boolean totalIsLowerBound,
                             int page, int pageSize) {

        public static ResultPage empty(int page, int pageSize) {
            return new ResultPage(List.of(), 0L, false, page, pageSize);
        }

        public boolean hasNext() {
            return (long) (page + 1) * pageSize < Math.min(total, MessageIndexService.MAX_WINDOW);
        }

        public boolean hasPrevious() {
            return page > 0;
        }

        public boolean windowExhausted() {
            return !hasNext() && total > MessageIndexService.MAX_WINDOW;
        }

        public long firstResultNumber() {
            return hits.isEmpty() ? 0 : (long) page * pageSize + 1;
        }

        public long lastResultNumber() {
            return hits.isEmpty() ? 0 : firstResultNumber() + hits.size() - 1;
        }
    }

    @ReadOnly
    public Set<Long> joinedChannelIds(User viewer) {
        return new LinkedHashSet<>(memberRepository.findChannelIdsForUser(viewer.id()));
    }

    private List<Long> readableChannelIds(long tenantId, Set<Long> joinedIds) {
        var ids = new LinkedHashSet<>(joinedIds);
        ids.addAll(channelRepository.findIdsByTenantIdAndType(tenantId, ChannelType.PUBLIC));
        return List.copyOf(ids);
    }

    @ReadOnly
    public ResultPage searchPage(User viewer, boolean platformAdmin, @Nullable String query,
                                 ScopeKind scope, @Nullable Channel channel,
                                 @Nullable Conversation conversation, int page, int pageSize) {
        int size = clamp(pageSize);
        int pageNumber = Math.max(page, 0);
        long offsetLong = (long) pageNumber * size;
        switch (scope) {
            case CHANNEL -> channelService.requireMember(channel, viewer);
            case CONVERSATION -> conversationService.requireMember(conversation, viewer);
            case EVERYWHERE -> {
                if (!platformAdmin) {
                    throw new AccessDeniedException("Admin role required for cross-channel search.");
                }
            }
            case ACCESSIBLE -> { /* ACL is applied in the Lucene filter */ }
        }
        var p = parsed(query);
        if (p == null || offsetLong >= MessageIndexService.MAX_WINDOW) {
            return ResultPage.empty(pageNumber, size);
        }
        int offset = (int) offsetLong;
        Set<Long> joinedIds = (scope == ScopeKind.CONVERSATION) ? Set.of() : joinedChannelIds(viewer);
        var raw = switch (scope) {
            case CHANNEL -> channelScopedPage(channel, viewer, p, offset, size);
            case CONVERSATION -> conversationScopedPage(conversation, viewer, p, offset, size);
            case ACCESSIBLE -> accessiblePage(viewer, p, joinedIds, offset, size);
            case EVERYWHERE -> everywherePage(viewer, p, offset, size);
        };
        return new ResultPage(resolveHits(raw.hits(), joinedIds), raw.totalHits(),
                raw.totalIsLowerBound(), pageNumber, size);
    }

    private MessageIndexService.Page channelScopedPage(Channel channel, User viewer, Parsed p,
                                                       int offset, int size) {
        if (p.inChannel() != null
                && !resolveInChannel(p.inChannel(), viewer, true).equals(channel.id())) {
            return MessageIndexService.Page.EMPTY;
        }
        return messageIndex.searchInChannelPage(
                viewer.tenantId(), channel.id(), p.body(), p.authors(), p.mentions(), offset, size);
    }

    private MessageIndexService.Page conversationScopedPage(Conversation conversation, User viewer, Parsed p,
                                                            int offset, int size) {
        if (p.inChannel() != null) return MessageIndexService.Page.EMPTY;
        return messageIndex.searchInConversationPage(
                viewer.tenantId(), conversation.id(), p.body(), p.authors(), p.mentions(), offset, size);
    }

    private MessageIndexService.Page accessiblePage(User viewer, Parsed p, Set<Long> joinedIds,
                                                    int offset, int size) {
        List<Long> channelIds;
        List<Long> conversationIds;
        if (p.inChannel() != null) {
            channelIds = List.of(resolveInChannel(p.inChannel(), viewer, true));
            conversationIds = List.of();
        } else {
            channelIds = readableChannelIds(viewer.tenantId(), joinedIds);
            conversationIds = conversationMemberRepository.findConversationIdsForUser(viewer.id());
        }
        if (channelIds.isEmpty() && conversationIds.isEmpty()) {
            return MessageIndexService.Page.EMPTY;
        }
        return messageIndex.searchAccessiblePage(viewer.tenantId(), channelIds, conversationIds,
                p.body(), p.authors(), p.mentions(), offset, size);
    }

    private MessageIndexService.Page everywherePage(User viewer, Parsed p, int offset, int size) {
        if (p.inChannel() != null) {
            return messageIndex.searchInChannelPage(viewer.tenantId(), resolveInChannel(p.inChannel(), viewer, false),
                    p.body(), p.authors(), p.mentions(), offset, size);
        }
        return messageIndex.searchEverywherePage(viewer.tenantId(), p.body(), p.authors(), p.mentions(), offset, size);
    }

    @ReadOnly
    public Map<Long, String> conversationLabels(User viewer, Collection<Conversation> conversations) {
        if (conversations.isEmpty()) return Map.of();
        var labels = new HashMap<Long, String>();
        var directIds = new ArrayList<Long>();
        for (var c : conversations) {
            if (c.type() == ConversationType.GROUP) {
                if (c.title() != null) labels.put(c.id(), c.title());
            } else {
                directIds.add(c.id());
            }
        }
        if (!directIds.isEmpty()) {
            for (var row : conversationMemberRepository.findCounterparts(directIds, viewer.id())) {
                var label = row.displayName() == null || row.displayName().isBlank()
                        ? row.username() : row.displayName();
                labels.putIfAbsent(row.conversationId(), label);
            }
        }
        return labels;
    }

    @ReadOnly
    public HitFilenames attachmentFilenames(List<SearchHit> hits) {
        if (hits.isEmpty()) return HitFilenames.EMPTY;
        var channelIds = new ArrayList<Long>();
        var conversationIds = new ArrayList<Long>();
        for (var hit : hits) {
            if (hit instanceof SearchHit.ChannelHit c) channelIds.add(c.message().id());
            else if (hit instanceof SearchHit.ConversationHit c) conversationIds.add(c.message().id());
        }
        return new HitFilenames(
                channelIds.isEmpty() ? Map.of()
                        : MessageIndexService.groupFilenames(
                                messageRepository.findIndexFilenamesByIds(channelIds)),
                conversationIds.isEmpty() ? Map.of()
                        : MessageIndexService.groupFilenames(
                                conversationMessageRepository.findIndexFilenamesByIds(conversationIds)));
    }

    public record HitFilenames(Map<Long, List<String>> channel, Map<Long, List<String>> conversation) {
        public static final HitFilenames EMPTY = new HitFilenames(Map.of(), Map.of());

        public List<String> of(SearchHit hit) {
            return switch (hit) {
                case SearchHit.ChannelHit c -> channel.getOrDefault(c.message().id(), List.of());
                case SearchHit.ConversationHit c -> conversation.getOrDefault(c.message().id(), List.of());
            };
        }
    }

    private List<SearchHit> resolveHits(List<MessageIndexService.Hit> hits, Set<Long> joinedIds) {
        if (hits.isEmpty()) return List.of();
        var channelMsgIds = hits.stream()
                .filter(h -> h.scope() == MessageIndexService.Scope.CHANNEL)
                .map(MessageIndexService.Hit::id)
                .toList();
        var convMsgIds = hits.stream()
                .filter(h -> h.scope() == MessageIndexService.Scope.CONVERSATION)
                .map(MessageIndexService.Hit::id)
                .toList();
        Map<Long, Message> channelRows = channelMsgIds.isEmpty() ? Map.of()
                : messageRepository.findLiveByIdIn(channelMsgIds).stream()
                        .collect(Collectors.toMap(Message::id, Function.identity()));
        Map<Long, ConversationMessage> convRows = convMsgIds.isEmpty() ? Map.of()
                : conversationMessageRepository.findByIdIn(convMsgIds).stream()
                        .collect(Collectors.toMap(ConversationMessage::id, Function.identity()));
        var out = new ArrayList<SearchHit>(hits.size());
        for (var hit : hits) {
            if (hit.scope() == MessageIndexService.Scope.CHANNEL) {
                var row = channelRows.get(hit.id());
                if (row != null) {
                    out.add(new SearchHit.ChannelHit(row, joinedIds.contains(row.channelId())));
                }
            } else {
                var row = convRows.get(hit.id());
                if (row != null) {
                    out.add(new SearchHit.ConversationHit(row));
                }
            }
        }
        return List.copyOf(out);
    }

    record Parsed(String body, Set<String> authors, Set<String> mentions, @Nullable String inChannel) {}

    static @Nullable Parsed parsed(@Nullable String raw) {
        if (raw == null) return null;
        Set<String> authors = new LinkedHashSet<>();
        Set<String> mentions = new LinkedHashSet<>();
        String inChannel = null;
        var body = new StringBuilder();
        for (var token : tokenize(raw)) {
            var lower = token.toLowerCase(Locale.ROOT);
            if (lower.startsWith(FROM_PREFIX)) {
                var value = strip(token.substring(FROM_PREFIX.length()), '@');
                if (!value.isEmpty()) {
                    authors.add(value.toLowerCase(Locale.ROOT));
                    continue;
                }
            } else if (lower.startsWith(IN_PREFIX)) {
                var value = strip(token.substring(IN_PREFIX.length()), '#');
                if (!value.isEmpty()) {
                    inChannel = value;
                    continue;
                }
            } else if (token.length() > 1 && token.charAt(0) == '@') {
                var value = token.substring(1);
                if (HANDLE.matcher(value).matches()) {
                    mentions.add(value.toLowerCase(Locale.ROOT));
                    continue;
                }
            }
            if (!body.isEmpty()) body.append(' ');
            body.append(asBodyText(token));
        }
        var text = body.toString().trim();
        var bodyOrNull = text.length() < 2 ? null : text;
        if (bodyOrNull == null && authors.isEmpty() && mentions.isEmpty()) return null;
        return new Parsed(bodyOrNull == null ? "" : bodyOrNull, authors, mentions, inChannel);
    }

    public static String highlightableBody(@Nullable String rawQuery) {
        var p = parsed(rawQuery);
        return p == null ? "" : p.body();
    }

    static List<String> tokenize(String raw) {
        var out = new ArrayList<String>();
        var current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && Character.isWhitespace(c)) {
                if (!current.isEmpty()) {
                    out.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }
        if (!current.isEmpty()) out.add(current.toString());
        return out;
    }

    /**
     * Escapes unquoted {@code :} characters so free-text tokens (including crafted inputs like
     * {@code ""author:alice}, {@code \"author:alice~1\"}, or {@code ""id:[0 TO z]}) cannot invoke
     * Lucene's {@code field:term} syntax. Tracks backslash escapes so {@code \"} does not toggle
     * quote state (matching Lucene's lexer), while colons inside balanced quotes (e.g.
     * {@code "http://..."}) stay unescaped for exact phrase searches. Backed by a second
     * defense-in-depth allowlist in {@code MessageIndexService.FuzzyTermQueryParser}.
     */
    private static String asBodyText(String token) {
        if (token.indexOf(':') < 0) return token;
        var sb = new StringBuilder(token.length() + 4);
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (escaped) {
                sb.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\') {
                sb.append(c);
                escaped = true;
            } else if (c == '"') {
                inQuotes = !inQuotes;
                sb.append(c);
            } else if (c == ':' && !inQuotes) {
                sb.append("\\:");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String strip(String value, char sigil) {
        return !value.isEmpty() && value.charAt(0) == sigil ? value.substring(1) : value;
    }

    private Long resolveInChannel(String name, User viewer, boolean enforceRead) {
        var channel = lookupChannel(viewer.tenantId(), name)
                .orElseThrow(() -> new PublicBadRequestException(unknownChannelMessage(name)));
        if (enforceRead) {
            try {
                channelService.requireMember(channel, viewer);
            } catch (AccessDeniedException e) {
                throw new PublicBadRequestException(unknownChannelMessage(name));
            }
        }
        return channel.id();
    }

    private Optional<Channel> lookupChannel(long tenantId, String name) {
        var direct = channelRepository.findFirstByTenantIdAndSlugOrNameIgnoreCase(tenantId, name);
        if (direct.isPresent()) return direct;
        var slugish = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-|-$)", "");
        return slugish.equals(name) ? Optional.empty()
                : channelRepository.findFirstByTenantIdAndSlugOrNameIgnoreCase(tenantId, slugish);
    }

    private static String unknownChannelMessage(String name) {
        return "No channel called #" + name + " that you can read.";
    }

    private static int clamp(int limit) {
        return Math.min(Math.max(limit, 1), MAX_PAGE_SIZE);
    }
}
