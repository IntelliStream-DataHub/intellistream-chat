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
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.UserRepository;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.transaction.SynchronousTransactionManager;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Extracts {@code @username} and broadcast ({@code @channel}, {@code @here}, {@code @everyone})
 * mentions outside code blocks/spans, resolves matching accounts in batch, and performs chunked
 * SQL {@code ON CONFLICT DO NOTHING} mention fan-out.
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
    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(TablesExtension.create(), AutolinkExtension.create()))
            .build();

    private final UserRepository users;
    private final ChannelMemberRepository channelMembers;
    private final PresenceTracker presence;
    private final JdbcOperations jdbc;
    private final SynchronousTransactionManager<Connection> txManager;

    public MentionService(UserRepository users,
                          ChannelMemberRepository channelMembers,
                          PresenceTracker presence,
                          JdbcOperations jdbc,
                          SynchronousTransactionManager<Connection> txManager) {
        this.users = users;
        this.channelMembers = channelMembers;
        this.presence = presence;
        this.jdbc = jdbc;
        this.txManager = txManager;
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
        var out = new LinkedHashSet<String>();
        var m = MENTION.matcher(nonCodeText(body));
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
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
     * Persists {@code message_mentions} rows for both personal {@code @user} mentions and
     * {@code @channel}/{@code @here}/{@code @everyone} broadcasts in chunked SQL statements.
     *
     * <p>Security & mute invariants (matching Spring's {@code MentionService}, N2):
     * <ul>
     *   <li>For non-{@link ChannelType#PUBLIC} channels, personal mentions are restricted strictly
     *       to current channel members so mentioning an outsider never leaks the private channel
     *       name or message snippet into their mention inbox.</li>
     *   <li>Broadcast mentions ({@code @channel}/{@code @here}/{@code @everyone}) exclude members
     *       whose effective channel notification level is {@code NONE}.</li>
     * </ul>
     *
     * @return all mentioned user ids for which rows were inserted (including offline members for
     *         {@code @channel}/{@code @everyone}; callers alerting live sockets filter by online state).
     */
    public Set<Long> recordChannelMentions(long messageId, Channel channel, long authorId, @Nullable String body) {
        if (channel == null || channel.id() == null) return Set.of();
        long channelId = channel.id();
        Set<String> handles = extractHandles(body);
        if (handles.isEmpty()) return Set.of();

        Set<Long> memberIdSet = null;
        if (channel.type() != ChannelType.PUBLIC) {
            memberIdSet = new HashSet<>(channelMembers.findUserIdsByChannelId(channelId));
        }

        Set<Long> targetUserIds = new LinkedHashSet<>();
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
                targetUserIds.add(u.id());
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
                            targetUserIds.add(member.userId());
                        }
                    }
                }
            } else {
                for (var member : unmutedMembers) {
                    if (member.userId() != null && member.userId() != authorId) {
                        targetUserIds.add(member.userId());
                    }
                }
            }
        }

        if (targetUserIds.isEmpty()) {
            return Set.of();
        }
        insertMentionsChunked(messageId, new ArrayList<>(targetUserIds));
        return targetUserIds;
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
