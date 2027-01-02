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

import ai.intellistream.chat.domain.ConversationReaction;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ConversationReactionRepository extends CrudRepository<ConversationReaction, Long> {

    List<ConversationReaction> findByConversationMessageIdOrderByCreatedAtAsc(Long conversationMessageId);

    List<ConversationReaction> findByConversationMessageIdInOrderByCreatedAtAsc(Collection<Long> conversationMessageIds);

    @Query("INSERT INTO conversation_reactions (conversation_message_id, user_id, emoji, created_at) "
            + "VALUES (:messageId, :userId, :emoji, :createdAt) "
            + "ON CONFLICT (conversation_message_id, user_id, emoji) DO NOTHING")
    void insertReactionIgnore(Long messageId, Long userId, String emoji, Instant createdAt);

    @Query("SELECT r.conversation_message_id AS message_id, r.user_id, u.username, r.emoji "
            + "FROM conversation_reactions r JOIN users u ON u.id = r.user_id "
            + "WHERE r.conversation_message_id = :messageId ORDER BY r.created_at ASC, r.id ASC")
    List<ReactionUserRow> findWithUserByMessageId(Long messageId);

    @Query("SELECT r.conversation_message_id AS message_id, r.user_id, u.username, r.emoji "
            + "FROM conversation_reactions r JOIN users u ON u.id = r.user_id "
            + "WHERE r.conversation_message_id IN (:messageIds) ORDER BY r.created_at ASC, r.id ASC")
    List<ReactionUserRow> findWithUserByMessageIdIn(Collection<Long> messageIds);

    long deleteByConversationMessageIdAndUserIdAndEmoji(Long conversationMessageId, Long userId, String emoji);

    void deleteByConversationMessageIdIn(Collection<Long> messageIds);
}
