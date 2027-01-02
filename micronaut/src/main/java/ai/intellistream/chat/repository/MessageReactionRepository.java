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

import ai.intellistream.chat.domain.MessageReaction;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface MessageReactionRepository extends CrudRepository<MessageReaction, Long> {

    List<MessageReaction> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    List<MessageReaction> findByMessageIdInOrderByCreatedAtAsc(Collection<Long> messageIds);

    @Query("INSERT INTO message_reactions (message_id, user_id, emoji, created_at) "
            + "VALUES (:messageId, :userId, :emoji, :createdAt) "
            + "ON CONFLICT (message_id, user_id, emoji) DO NOTHING")
    void insertReactionIgnore(Long messageId, Long userId, String emoji, Instant createdAt);

    @Query("SELECT r.message_id, r.user_id, u.username, r.emoji "
            + "FROM message_reactions r JOIN users u ON u.id = r.user_id "
            + "WHERE r.message_id = :messageId ORDER BY r.created_at ASC, r.id ASC")
    List<ReactionUserRow> findWithUserByMessageId(Long messageId);

    @Query("SELECT r.message_id, r.user_id, u.username, r.emoji "
            + "FROM message_reactions r JOIN users u ON u.id = r.user_id "
            + "WHERE r.message_id IN (:messageIds) ORDER BY r.created_at ASC, r.id ASC")
    List<ReactionUserRow> findWithUserByMessageIdIn(Collection<Long> messageIds);

    long deleteByMessageIdAndUserIdAndEmoji(Long messageId, Long userId, String emoji);

    void deleteByMessageIdIn(Collection<Long> messageIds);
}
