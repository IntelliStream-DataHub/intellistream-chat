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
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.MessageMentionRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.web.dto.MentionCandidateDto;
import ai.intellistream.chat.web.dto.MentionInboxItemDto;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.commonmark.ext.autolink.AutolinkExtension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Extracts {@code @username} and broadcast ({@code @channel}, {@code @here}, {@code @everyone})
 * mentions outside code blocks/spans, resolves matching accounts in batch, performs chunked
 * SQL {@code ON CONFLICT DO NOTHING} mention fan-out, and backs the mention inbox & typeahead.
 */
@Singleton
public class MentionService {

    public static final Pattern MENTION = Pattern.compile(
            "(?:^|(?<=[\\s(\\[]))@([A-Za-z0-9_][A-Za-z0-9_.-]{0,98}[A-Za-z0-9_])");

    public enum Broadcast {
        CHANNEL,
        HERE,
        EVERYONE;

        public String handle() {
            return name().toLowerCase(Locale.ROOT);
        }

        public Broadcast audience() {
            return this == HERE ? HERE : CHANNEL;
        }
    }

    private static final Map<String, Broadcast> BROADCAST_HANDLES = Map.of(
            "channel", Broadcast.CHANNEL,
            "here", Broadcast.HERE,
            "everyone", Broadcast.EVERYONE);

    private static final int FAN_OUT_CHUNK = 500;
    private static final int MAX_INBOX_LIMIT = 100;
    private static final int MAX_CANDIDATE_LIMIT = 20;
    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(TablesExtension.create(), AutolinkExtension.create()))
            .build();

    private final UserRepository users;
    private final ChannelMemberRepository channelMembers;
    private final @Nullable ConversationMemberRepository conversationMembers;
    private final @Nullable MessageMentionRepository messageMentions;
    private final PresenceTracker presence;
    private final JdbcOperations jdbc;
    private final SynchronousTransactionManager<Connection> txManager;

    @Inject
    public MentionService(UserRepository users,
                          ChannelMemberRepository channelMembers,
                          ConversationMemberRepository conversationMembers,
                          MessageMentionRepository messageMentions,
                          PresenceTracker presence,
                          JdbcOperations jdbc,
                          SynchronousTransactionManager<Connection> txManager) {
        this.users = users;
        this.channelMembers = channelMembers;
        this.conversationMembers = conversationMembers;
        this.messageMentions = messageMentions;
        this.presence = presence;
        this.jdbc = jdbc;
        this.txManager = txManager;
    }

    public MentionService(UserRepository users,
                          ChannelMemberRepository channelMembers,
                          PresenceTracker presence,
                          JdbcOperations jdbc,
                          SynchronousTransactionManager<Connection> txManager) {
        this(users, channelMembers, null, null, presence, jdbc, txManager);
    }

    public static @Nullable Broadcast broadcastFor(@Nullable String handle) {
        return handle == null ? null : BROADCAST_HANDLES.get(handle.toLowerCase(Locale.ROOT));
    }

    public static List<Broadcast> broadcasts() {
        return List.of(Broadcast.CHANNEL, Broadcast.HERE, Broadcast.EVERYONE);
    }

    public static @Nullable Broadcast broadcastAmong(Set<String> handles) {
        Broadcast here = null;
        for (String h : handles) {
            var b = broadcastFor(h);
            if (b == null) continue;
            if (b.audience() == Broadcast.CHANNEL) return b;
            here = b;
        }
        return here;
    }

    /** Extract candidate handles outside inline/fenced code spans (N21). */
    public Set<String> extractHandles(@Nullable String body) {
        if (body == null || body.isEmpty() || body.indexOf('@') < 0) {
            return Set.of();
        }
        // Fast path: when body contains no Markdown syntax characters that can open code spans/blocks,
        // emphasis, links, quotes, tables, escapes, or HTML entities/blocks, scanning raw text is
        // strictly equivalent to walking CommonMark Text nodes while skipping an AST parse.
        String text = hasPotentialMarkdown(body) ? nonCodeText(body) : body;
        return matchHandles(text);
    }

    /** Visible for parity testing against the fast path. */
    Set<String> extractHandlesViaAst(@Nullable String body) {
        if (body == null || body.isEmpty() || body.indexOf('@') < 0) {
            return Set.of();
        }
        return matchHandles(nonCodeText(body));
    }

    private static Set<String> matchHandles(String text) {
        var m = MENTION.matcher(text);
        if (!m.find()) {
            return Set.of();
        }
        var out = new LinkedHashSet<String>(4);
        do {
            out.add(m.group(1));
        } while (m.find());
        return out;
    }

    static boolean hasPotentialMarkdown(String body) {
        int spaces = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            switch (c) {
                case '`', '~', '<', '>', '\t', '*', '_', '[', ']', '(', ')', '\\', '|', '&' -> {
                    return true;
                }
                case ' ' -> {
                    if (++spaces >= 4) return true;
                }
                default -> spaces = 0;
            }
        }
        return false;
    }

    /** Lower-cased existing usernames referenced by {@code body} (excluding reserved broadcasts). */
    public Set<String> resolvedUsernames(@Nullable String body) {
        Set<String> handles = extractHandles(body);
        if (handles.isEmpty()) return Set.of();
        return resolveLowerHandles(handles);
    }

    /** Batch-resolve all distinct existing {@code @handle} usernames across a page of bodies in 1 query. */
    public Set<String> resolveUsernamesBatch(@Nullable Collection<String> bodies) {
        if (bodies == null || bodies.isEmpty()) return Set.of();
        Set<String> handles = new HashSet<>();
        for (String body : bodies) {
            handles.addAll(extractHandles(body));
        }
        if (handles.isEmpty()) return Set.of();
        return resolveLowerHandles(handles);
    }

    /**
     * Synchronizes {@code message_mentions} rows for a channel message (deleting existing rows when
     * {@code isNewMessage} is false) inside a write transaction and returns the mentioned usernames.
     *
     * <p>Security & mute invariants:
     * <ul>
     *   <li>For non-{@link ChannelType#PUBLIC} channels, personal mentions are restricted strictly
     *       to current channel members so mentioning an outsider never leaks the private channel
     *       name or message snippet into their mention inbox (N2).</li>
     *   <li>Self-mentions (author) and suspended accounts are intentionally excluded so neither
     *       generates spurious inbox badges or alerts.</li>
     *   <li>Broadcast mentions ({@code @channel}/{@code @here}/{@code @everyone}) exclude members
     *       whose effective channel notification level is {@code NONE}.</li>
     * </ul>
     */
    public List<String> syncMentions(long messageId, Channel channel, long authorId,
                                     @Nullable String body, boolean isNewMessage) {
        if (channel == null || channel.id() == null) return List.of();
        return txManager.executeWrite(status -> {
            if (!isNewMessage && messageMentions != null) {
                messageMentions.deleteByMessageId(messageId);
            }
            var targets = computeChannelMentionTargets(channel, authorId, body);
            if (targets.isEmpty()) {
                return List.of();
            }
            insertMentionsChunked(messageId, new ArrayList<>(targets.keySet()));
            return List.copyOf(targets.values());
        });
    }

    /**
     * Persists {@code message_mentions} rows for a channel message inside a write transaction and
     * returns the mentioned user ids.
     */
    public Set<Long> recordChannelMentions(long messageId, Channel channel, long authorId, @Nullable String body) {
        if (channel == null || channel.id() == null) return Set.of();
        return txManager.executeWrite(status -> {
            var targets = computeChannelMentionTargets(channel, authorId, body);
            if (targets.isEmpty()) {
                return Set.of();
            }
            insertMentionsChunked(messageId, new ArrayList<>(targets.keySet()));
            return Set.copyOf(targets.keySet());
        });
    }

    public List<MentionInboxItemDto> unreadInbox(User viewer, int limit) {
        if (messageMentions == null || viewer.id() == null) return List.of();
        int capped = Math.min(Math.max(limit, 1), MAX_INBOX_LIMIT);
        return txManager.executeRead(status -> messageMentions.findUnreadInbox(viewer.id(), capped).stream()
                .map(r -> MentionInboxItemDto.of(r.messageId(), r.channelId(), r.channelSlug(), r.channelName(),
                        r.authorUsername(), r.authorDisplayName(), r.bodyMarkdown(), r.createdAt()))
                .toList());
    }

    public long unreadInboxCount(User viewer) {
        if (messageMentions == null || viewer.id() == null) return 0L;
        return txManager.executeRead(status -> messageMentions.countUnreadInbox(viewer.id()));
    }

    public List<String> usernamesForMessage(long messageId) {
        if (messageMentions == null) return List.of();
        return txManager.executeRead(status -> messageMentions.findUsernamesByMessageId(messageId));
    }

    /**
     * Scoped @-mention autocomplete candidates for a channel. Broadcast handles appear first when
     * their prefix matches, followed by channel members, and (for PUBLIC channels only) padded with
     * non-members up to {@code limit}.
     */
    public List<MentionCandidateDto> candidatesInChannel(Channel channel, @Nullable String q, int limit) {
        int capped = Math.min(Math.max(limit, 1), MAX_CANDIDATE_LIMIT);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String pattern = UserService.containsPattern(needle);
        return txManager.executeRead(status -> {
            var out = new ArrayList<MentionCandidateDto>(capped);
            var unmuted = channelMembers.findUnmutedMembersByChannelId(channel.id());
            int allCount = unmuted.size();
            int onlineCount = 0;
            var onlineNames = presence.onlineUsernamesView();
            if (!onlineNames.isEmpty()) {
                for (var m : unmuted) {
                    if (m.username() != null && onlineNames.contains(m.username())) {
                        onlineCount++;
                    }
                }
            }
            for (Broadcast b : broadcasts()) {
                if (out.size() >= capped) break;
                if (needle.isEmpty() || b.handle().startsWith(needle)) {
                    int cnt = b.audience() == Broadcast.HERE ? onlineCount : allCount;
                    out.add(MentionCandidateDto.broadcast(b.handle(), cnt));
                }
            }
            int remaining = capped - out.size();
            if (remaining <= 0) return out;
            var members = users.searchChannelMembersForMention(channel.id(), pattern, remaining);
            for (User u : members) {
                out.add(MentionCandidateDto.user(u.username(), u.displayName(), true, u.hasAvatar(), u.avatarVersion()));
            }
            remaining = capped - out.size();
            if (remaining > 0 && channel.type() == ChannelType.PUBLIC) {
                var others = users.searchNonChannelMembersForMention(channel.id(), pattern, remaining);
                for (User u : others) {
                    out.add(MentionCandidateDto.user(u.username(), u.displayName(), false, u.hasAvatar(), u.avatarVersion()));
                }
            }
            return out;
        });
    }

    /** Scoped @-mention autocomplete candidates for a DM or group conversation. */
    public List<MentionCandidateDto> candidatesInConversation(Conversation conversation, @Nullable String q, int limit) {
        int capped = Math.min(Math.max(limit, 1), MAX_CANDIDATE_LIMIT);
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String pattern = UserService.containsPattern(needle);
        return txManager.executeRead(status -> {
            var out = new ArrayList<MentionCandidateDto>(capped);
            if (conversationMembers != null) {
                var memberNames = conversationMembers.findMemberUsernamesByConversationId(conversation.id());
                int allCount = memberNames.size();
                int onlineCount = 0;
                var onlineNames = presence.onlineUsernamesView();
                if (!onlineNames.isEmpty()) {
                    for (String name : memberNames) {
                        if (name != null && onlineNames.contains(name)) onlineCount++;
                    }
                }
                for (Broadcast b : broadcasts()) {
                    if (out.size() >= capped) break;
                    if (needle.isEmpty() || b.handle().startsWith(needle)) {
                        int cnt = b.audience() == Broadcast.HERE ? onlineCount : allCount;
                        out.add(MentionCandidateDto.broadcast(b.handle(), cnt));
                    }
                }
            }
            int remaining = capped - out.size();
            if (remaining <= 0) return out;
            var members = users.searchConversationMembersForMention(conversation.id(), pattern, remaining);
            for (User u : members) {
                out.add(MentionCandidateDto.user(u.username(), u.displayName(), true, u.hasAvatar(), u.avatarVersion()));
            }
            return out;
        });
    }

    private Map<Long, String> computeChannelMentionTargets(Channel channel, long authorId, @Nullable String body) {
        long channelId = channel.id();
        Set<String> handles = extractHandles(body);
        if (handles.isEmpty()) return Map.of();

        Set<Long> memberIdSet = null;
        if (channel.type() != ChannelType.PUBLIC) {
            memberIdSet = new HashSet<>(channelMembers.findUserIdsByChannelId(channelId));
        }

        var targets = new LinkedHashMap<Long, String>();
        List<String> personalLower = new ArrayList<>();
        for (String h : handles) {
            if (broadcastFor(h) == null) {
                personalLower.add(h.toLowerCase(Locale.ROOT));
            }
        }
        if (!personalLower.isEmpty()) {
            for (User u : users.findByLowerUsernameIn(personalLower)) {
                if (u.id() == null || u.id() == authorId || u.isSuspended()) continue;
                if (memberIdSet != null && !memberIdSet.contains(u.id())) continue;
                targets.put(u.id(), u.username());
            }
        }

        Broadcast broadcast = broadcastAmong(handles);
        if (broadcast != null) {
            var unmutedMembers = channelMembers.findUnmutedMembersByChannelId(channelId);
            if (broadcast.audience() == Broadcast.HERE) {
                Set<String> onlineNames = presence.onlineUsernamesView();
                if (!onlineNames.isEmpty()) {
                    for (var member : unmutedMembers) {
                        if (member.userId() != null && member.userId() != authorId
                                && member.username() != null && onlineNames.contains(member.username())) {
                            targets.put(member.userId(), member.username());
                        }
                    }
                }
            } else {
                for (var member : unmutedMembers) {
                    if (member.userId() != null && member.userId() != authorId && member.username() != null) {
                        targets.put(member.userId(), member.username());
                    }
                }
            }
        }
        return targets;
    }

    private void insertMentionsChunked(long messageId, List<Long> userIds) {
        for (int from = 0; from < userIds.size(); from += FAN_OUT_CHUNK) {
            List<Long> chunk = userIds.subList(from, Math.min(from + FAN_OUT_CHUNK, userIds.size()));
            StringBuilder placeholders = new StringBuilder(chunk.size() * 2);
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) placeholders.append(',');
                placeholders.append('?');
            }
            String sql = "INSERT INTO message_mentions (message_id, user_id) "
                    + "SELECT ?, u.id FROM users u WHERE u.id IN (" + placeholders + ") "
                    + "ON CONFLICT (message_id, user_id) DO NOTHING";
            jdbc.prepareStatement(sql, ps -> {
                ps.setLong(1, messageId);
                for (int i = 0; i < chunk.size(); i++) {
                    ps.setLong(i + 2, chunk.get(i));
                }
                ps.executeUpdate();
                return null;
            });
        }
    }

    private Set<String> resolveLowerHandles(Set<String> handles) {
        List<String> candidates = new ArrayList<>(handles.size());
        for (String h : handles) {
            if (broadcastFor(h) == null) {
                candidates.add(h.toLowerCase(Locale.ROOT));
            }
        }
        if (candidates.isEmpty()) return Set.of();
        return txManager.executeRead(status -> {
            var found = new HashSet<String>(candidates.size());
            for (User u : users.findByLowerUsernameIn(candidates)) {
                if (u.username() != null) {
                    found.add(u.username().toLowerCase(Locale.ROOT));
                }
            }
            return found;
        });
    }

    private static String nonCodeText(String body) {
        var doc = PARSER.parse(body);
        var sb = new StringBuilder(body.length());
        doc.accept(new AbstractVisitor() {
            @Override
            public void visit(Text text) {
                sb.append(text.getLiteral()).append(' ');
            }
        });
        return sb.toString();
    }
}
