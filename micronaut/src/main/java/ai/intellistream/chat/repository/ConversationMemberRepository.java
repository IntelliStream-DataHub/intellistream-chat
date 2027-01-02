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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.NotificationLevel;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ConversationMemberRepository extends CrudRepository<ConversationMember, Long> {

    Optional<ConversationMember> findByConversationIdAndUserId(Long conversationId, Long userId);

    boolean existsByConversationIdAndUserId(Long conversationId, Long userId);

    List<ConversationMember> findByConversationIdOrderByJoinedAtAsc(Long conversationId);

    List<ConversationMember> findByUserId(Long userId);

    @Query("INSERT INTO conversation_members (tenant_id, conversation_id, user_id, joined_at, notify_level) "
            + "VALUES (:tenantId, :conversationId, :userId, :joinedAt, 'DEFAULT') "
            + "ON CONFLICT (conversation_id, user_id) DO NOTHING")
    void insertMemberIgnore(Long tenantId, Long conversationId, Long userId, Instant joinedAt);

    @Query("SELECT c.* FROM conversation_members cm JOIN conversations c ON c.id = cm.conversation_id "
            + "WHERE cm.user_id = :userId ORDER BY c.created_at DESC, c.id DESC")
    List<Conversation> findConversationsForUser(Long userId);

    @Query("SELECT cm.conversation_id FROM conversation_members cm WHERE cm.user_id = :userId")
    List<Long> findConversationIdsForUser(Long userId);

    @Query("SELECT cm.user_id FROM conversation_members cm WHERE cm.conversation_id = :conversationId")
    List<Long> findUserIdsByConversationId(Long conversationId);

    @Query("SELECT cm.conversation_id AS id, cm.notify_level FROM conversation_members cm WHERE cm.user_id = :userId")
    List<NotifyLevelRow> findNotifyLevelsForUser(Long userId);

    @Query("SELECT cm.conversation_id, u.id AS user_id, u.username, u.display_name, "
            + "u.avatar_storage_key, u.avatar_updated_at "
            + "FROM conversation_members cm JOIN users u ON u.id = cm.user_id "
            + "WHERE cm.conversation_id IN (:conversationIds) AND u.id <> :excludeUserId")
    List<CounterpartUserRow> findCounterparts(Collection<Long> conversationIds, Long excludeUserId);

    @Query("UPDATE conversation_members SET last_read_at = :at WHERE conversation_id = :conversationId AND user_id = :userId")
    long updateLastReadAt(Long conversationId, Long userId, Instant at);

    @Query("UPDATE conversation_members SET notify_level = :level WHERE id = :id")
    long updateNotifyLevel(Long id, NotificationLevel level);

    @Query("UPDATE conversation_members SET last_email_message_at = GREATEST(COALESCE(last_email_message_at, '-infinity'::timestamptz), :watermark) "
            + "WHERE user_id = :userId")
    long seedEmailWatermarkForUser(Long userId, Instant watermark);

    @Query("SELECT msg.conversation_id AS id, COUNT(*) AS cnt "
            + "FROM conversation_messages msg "
            + "JOIN conversation_members cmem ON cmem.conversation_id = msg.conversation_id AND cmem.user_id = :userId "
            + "JOIN (SELECT conversation_id, COUNT(*) AS member_count FROM conversation_members "
            + "      WHERE conversation_id IN (:convIds) GROUP BY conversation_id) mc "
            + "  ON mc.conversation_id = msg.conversation_id "
            + "WHERE msg.conversation_id IN (:convIds) "
            + "AND (msg.author_id <> :userId OR mc.member_count = 1) "
            + "AND msg.created_at > COALESCE(cmem.last_read_at, '-infinity'::timestamptz) "
            + "GROUP BY msg.conversation_id")
    List<IdCountRow> countUnreadPerConversation(Long userId, Collection<Long> convIds);

    @Query("SELECT u.username FROM conversation_members cm JOIN users u ON u.id = cm.user_id "
            + "WHERE cm.conversation_id = :conversationId")
    List<String> findMemberUsernamesByConversationId(Long conversationId);

    @Query("UPDATE conversation_members SET "
            + "last_email_notified_at = CASE WHEN last_email_notified_at IS NULL OR last_email_notified_at < :notifiedAt THEN :notifiedAt ELSE last_email_notified_at END, "
            + "last_email_message_at = CASE WHEN last_email_message_at IS NULL OR last_email_message_at < :newestMessageAt THEN :newestMessageAt ELSE last_email_message_at END "
            + "WHERE id = :memberId")
    long stampEmailNotified(Long memberId, Instant notifiedAt, Instant newestMessageAt);

    void deleteByConversationIdAndUserId(Long conversationId, Long userId);
}
