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

import ai.intellistream.chat.domain.MessageSave;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface MessageSaveRepository extends CrudRepository<MessageSave, Long> {

    List<MessageSave> findByUserIdOrderByCreatedAtDesc(Long userId);

    @Query("SELECT s.* FROM message_saves s "
            + "LEFT JOIN messages m ON m.id = s.message_id "
            + "WHERE s.user_id = :userId "
            + "AND (s.message_id IS NULL OR m.deleted_at IS NULL) "
            + "ORDER BY s.created_at DESC, s.id DESC "
            + "LIMIT :limit OFFSET :offset")
    List<MessageSave> findPageForUser(Long userId, int limit, int offset);

    long countByUserId(Long userId);

    boolean existsByUserIdAndMessageId(Long userId, Long messageId);

    boolean existsByUserIdAndConversationMessageId(Long userId, Long conversationMessageId);

    @Query("INSERT INTO message_saves (user_id, message_id, created_at) "
            + "VALUES (:userId, :messageId, :createdAt) "
            + "ON CONFLICT (user_id, message_id) WHERE message_id IS NOT NULL DO NOTHING")
    void insertMessageSaveIgnore(Long userId, Long messageId, Instant createdAt);

    @Query("INSERT INTO message_saves (user_id, conversation_message_id, created_at) "
            + "VALUES (:userId, :conversationMessageId, :createdAt) "
            + "ON CONFLICT (user_id, conversation_message_id) WHERE conversation_message_id IS NOT NULL DO NOTHING")
    void insertConversationSaveIgnore(Long userId, Long conversationMessageId, Instant createdAt);

    @Query("SELECT s.message_id FROM message_saves s "
            + "JOIN messages m ON m.id = s.message_id "
            + "WHERE s.user_id = :userId AND m.channel_id = :channelId AND m.deleted_at IS NULL")
    List<Long> findSavedMessageIdsInChannel(Long userId, Long channelId);

    @Query("SELECT s.conversation_message_id FROM message_saves s "
            + "JOIN conversation_messages cm ON cm.id = s.conversation_message_id "
            + "WHERE s.user_id = :userId AND cm.conversation_id = :conversationId")
    List<Long> findSavedMessageIdsInConversation(Long userId, Long conversationId);

    @Query("SELECT s.message_id FROM message_saves s "
            + "WHERE s.user_id = :userId AND s.message_id IN (:messageIds)")
    List<Long> findSavedMessageIdsAmong(Long userId, Collection<Long> messageIds);

    long deleteByUserIdAndMessageId(Long userId, Long messageId);

    long deleteByUserIdAndConversationMessageId(Long userId, Long conversationMessageId);
}
