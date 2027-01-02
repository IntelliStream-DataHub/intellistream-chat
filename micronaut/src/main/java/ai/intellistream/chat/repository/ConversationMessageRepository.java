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

    Optional<ConversationMessage> findByIdAndTenantId(Long id, Long tenantId);

    List<ConversationMessage> findByIdIn(Collection<Long> ids);

    @Query("SELECT * FROM conversation_messages WHERE id = :id FOR UPDATE")
    Optional<ConversationMessage> findByIdForUpdate(Long id);

    /** Tenant-scoped row lock so cross-tenant delete attempts never lock another tenant's row. */
    @Query("SELECT * FROM conversation_messages WHERE id = :id AND tenant_id = :tenantId FOR UPDATE")
    Optional<ConversationMessage> findByIdAndTenantIdForUpdate(Long id, Long tenantId);

    @Query("SELECT id FROM conversation_messages WHERE parent_id = :parentId ORDER BY id FOR UPDATE")
    List<Long> lockReplyIdsByParentId(Long parentId);

    @Query("SELECT * FROM conversation_messages WHERE conversation_id = :conversationId AND parent_id IS NULL "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<ConversationMessage> findRecentTopLevel(Long conversationId, int limit);

    @Query("SELECT * FROM conversation_messages WHERE conversation_id = :conversationId AND parent_id IS NULL "
            + "AND created_at > :after ORDER BY created_at ASC, id ASC LIMIT :limit")
    List<ConversationMessage> findTopLevelAfterTimestamp(Long conversationId, Instant after, int limit);

    @Query("SELECT * FROM conversation_messages WHERE conversation_id = :conversationId AND parent_id IS NULL "
            + "AND (created_at < :beforeCreatedAt OR (created_at = :beforeCreatedAt AND id < :beforeId)) "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<ConversationMessage> findTopLevelBefore(Long conversationId, Instant beforeCreatedAt, Long beforeId, int limit);

    @Query("SELECT * FROM conversation_messages WHERE parent_id = :parentId ORDER BY created_at ASC, id ASC")
    List<ConversationMessage> findReplies(Long parentId);

    @Query("SELECT COUNT(*) FROM conversation_messages WHERE parent_id = :parentId")
    long countByParentId(Long parentId);

    @Query("SELECT parent_id AS id, COUNT(*) AS cnt FROM conversation_messages "
            + "WHERE parent_id IN (:parentIds) GROUP BY parent_id")
    List<IdCountRow> countRepliesByParentIds(Collection<Long> parentIds);

    @Query("SELECT DISTINCT u.id AS user_id, u.username "
            + "FROM conversation_messages m JOIN users u ON u.id = m.author_id "
            + "WHERE m.id = :parentId OR m.parent_id = :parentId")
    List<UnmutedMemberRow> findThreadParticipants(Long parentId);

    @Query("UPDATE conversation_messages SET body_markdown = :body, edited_at = :editedAt WHERE id = :id")
    long updateBody(Long id, String body, Instant editedAt);

    @Query("SELECT filename FROM conversation_attachments WHERE conversation_message_id = :messageId AND deleted_at IS NULL ORDER BY id ASC")
    List<String> findIndexFilenames(Long messageId);

    @Query("SELECT conversation_message_id AS message_id, filename FROM conversation_attachments "
            + "WHERE conversation_message_id IN (:messageIds) AND deleted_at IS NULL ORDER BY id ASC")
    List<MessageFilenameRow> findIndexFilenamesByIds(Collection<Long> messageIds);

    @Query("SELECT id FROM conversation_messages")
    List<Long> findAllIds();

    @Query("SELECT m.id, m.tenant_id, m.conversation_id AS container_id, u.username AS author, m.body_markdown "
            + "FROM conversation_messages m JOIN users u ON u.id = m.author_id "
            + "WHERE m.id IN (:ids)")
    List<MessageIndexRow> findIndexRowsByIds(Collection<Long> ids);

    @Query("SELECT m.id, m.tenant_id, m.conversation_id AS container_id, u.username AS author, m.body_markdown "
            + "FROM conversation_messages m JOIN users u ON u.id = m.author_id "
            + "WHERE m.author_id = :authorId ORDER BY m.id ASC")
    List<MessageIndexRow> findIndexRowsByAuthorId(Long authorId);

    void deleteByIdIn(Collection<Long> ids);
}
