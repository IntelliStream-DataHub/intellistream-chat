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

package ai.intellistream.chat.repository;

import ai.intellistream.chat.domain.MessageMention;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.util.Collection;
import java.util.List;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface MessageMentionRepository extends CrudRepository<MessageMention, Long> {

    List<MessageMention> findByMessageId(Long messageId);

    @Query("SELECT u.username FROM message_mentions mm JOIN users u ON u.id = mm.user_id "
            + "WHERE mm.message_id = :messageId ORDER BY u.username ASC")
    List<String> findUsernamesByMessageId(Long messageId);

    @Query("SELECT msg.channel_id AS id, COUNT(*) AS cnt "
            + "FROM message_mentions mn "
            + "JOIN users viewer ON viewer.id = mn.user_id "
            + "JOIN messages msg ON msg.id = mn.message_id AND msg.tenant_id = viewer.tenant_id "
            + "LEFT JOIN channel_reads cr ON cr.channel_id = msg.channel_id AND cr.user_id = mn.user_id "
            + "WHERE mn.user_id = :userId "
            + "AND msg.channel_id IN (:channelIds) "
            + "AND msg.deleted_at IS NULL "
            + "AND msg.created_at > COALESCE(cr.last_read_at, '-infinity'::timestamptz) "
            + "AND (EXISTS (SELECT 1 FROM channels ch WHERE ch.id = msg.channel_id AND ch.tenant_id = viewer.tenant_id AND ch.type = 'PUBLIC') "
            + "  OR EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = msg.channel_id AND cm.user_id = :userId)) "
            + "GROUP BY msg.channel_id")
    List<IdCountRow> countMentionsPerChannel(Long userId, Collection<Long> channelIds);

    @Query("SELECT COUNT(*) "
            + "FROM message_mentions mn "
            + "JOIN users viewer ON viewer.id = mn.user_id "
            + "JOIN messages msg ON msg.id = mn.message_id AND msg.tenant_id = viewer.tenant_id "
            + "LEFT JOIN channel_reads cr ON cr.channel_id = msg.channel_id AND cr.user_id = mn.user_id "
            + "WHERE mn.user_id = :userId "
            + "AND msg.deleted_at IS NULL "
            + "AND msg.created_at > COALESCE(cr.last_read_at, '-infinity'::timestamptz) "
            + "AND (EXISTS (SELECT 1 FROM channels ch WHERE ch.id = msg.channel_id AND ch.tenant_id = viewer.tenant_id AND ch.type = 'PUBLIC') "
            + "  OR EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = msg.channel_id AND cm.user_id = :userId))")
    long countUnreadInbox(Long userId);

    @Query("SELECT msg.id AS message_id, ch.id AS channel_id, ch.slug AS channel_slug, ch.name AS channel_name, "
            + "a.username AS author_username, a.display_name AS author_display_name, "
            + "msg.body_markdown AS body_markdown, msg.created_at AS created_at "
            + "FROM message_mentions mn "
            + "JOIN users viewer ON viewer.id = mn.user_id "
            + "JOIN messages msg ON msg.id = mn.message_id AND msg.tenant_id = viewer.tenant_id "
            + "JOIN channels ch ON ch.id = msg.channel_id AND ch.tenant_id = viewer.tenant_id "
            + "JOIN users a ON a.id = msg.author_id "
            + "LEFT JOIN channel_reads cr ON cr.channel_id = msg.channel_id AND cr.user_id = mn.user_id "
            + "WHERE mn.user_id = :userId "
            + "AND msg.deleted_at IS NULL "
            + "AND msg.created_at > COALESCE(cr.last_read_at, '-infinity'::timestamptz) "
            + "AND (ch.type = 'PUBLIC' "
            + "  OR EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = ch.id AND cm.user_id = :userId)) "
            + "ORDER BY msg.created_at DESC, msg.id DESC "
            + "LIMIT :limit")
    List<MentionInboxRow> findUnreadInbox(Long userId, int limit);

    void deleteByMessageId(Long messageId);

    void deleteByMessageIdIn(Collection<Long> messageIds);
}
