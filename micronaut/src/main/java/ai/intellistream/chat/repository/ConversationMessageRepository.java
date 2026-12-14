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

import ai.intellistream.chat.domain.ConversationMessage;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ConversationMessageRepository extends CrudRepository<ConversationMessage, Long> {

    @Query("SELECT * FROM conversation_messages WHERE id = :id FOR UPDATE")
    Optional<ConversationMessage> findByIdForUpdate(Long id);

    @Query("SELECT id FROM conversation_messages WHERE parent_id = :parentId ORDER BY id FOR UPDATE")
    List<Long> lockReplyIdsByParentId(Long parentId);

    @Query("SELECT * FROM conversation_messages WHERE conversation_id = :conversationId AND parent_id IS NULL "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<ConversationMessage> findRecentTopLevel(Long conversationId, int limit);

    @Query("SELECT * FROM conversation_messages WHERE conversation_id = :conversationId AND parent_id IS NULL "
            + "AND (created_at < :beforeCreatedAt OR (created_at = :beforeCreatedAt AND id < :beforeId)) "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<ConversationMessage> findTopLevelBefore(Long conversationId, Instant beforeCreatedAt, Long beforeId, int limit);

    @Query("SELECT * FROM conversation_messages WHERE parent_id = :parentId ORDER BY created_at ASC, id ASC")
    List<ConversationMessage> findReplies(Long parentId);

    void deleteByIdIn(Collection<Long> ids);
}
