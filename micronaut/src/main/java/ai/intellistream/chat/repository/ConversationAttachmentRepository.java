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

import ai.intellistream.chat.domain.ConversationAttachment;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ConversationAttachmentRepository extends CrudRepository<ConversationAttachment, Long> {

    Optional<ConversationAttachment> findByIdAndTenantId(Long id, Long tenantId);

    @Query("SELECT * FROM conversation_attachments WHERE id = :id FOR UPDATE")
    Optional<ConversationAttachment> findByIdForUpdate(Long id);

    @Query("SELECT * FROM conversation_attachments WHERE id = :id AND tenant_id = :tenantId FOR UPDATE")
    Optional<ConversationAttachment> findByIdAndTenantIdForUpdate(Long id, Long tenantId);

    @Query("SELECT id FROM conversation_attachments WHERE conversation_message_id IN (:messageIds) ORDER BY id FOR UPDATE")
    List<Long> lockByMessageIds(Collection<Long> messageIds);

    @Query("SELECT a.id AS attachment_id, m.author_id AS author_id, a.size_bytes AS size_bytes, a.storage_key AS storage_key "
            + "FROM conversation_attachments a JOIN conversation_messages m ON m.id = a.conversation_message_id "
            + "WHERE a.conversation_message_id IN (:messageIds) AND a.deleted_at IS NULL ORDER BY a.id")
    List<AttachmentCreditRow> findLiveCreditsByMessageIds(Collection<Long> messageIds);

    List<ConversationAttachment> findByConversationMessageIdAndDeletedAtIsNullOrderByCreatedAtAsc(Long conversationMessageId);

    @Query("SELECT * FROM conversation_attachments WHERE conversation_message_id = :messageId ORDER BY created_at ASC, id ASC")
    List<ConversationAttachment> findByConversationMessageIdOrderByCreatedAtAsc(Long messageId);

    @Query("SELECT * FROM conversation_attachments WHERE conversation_message_id IN (:messageIds) ORDER BY created_at ASC, id ASC")
    List<ConversationAttachment> findByConversationMessageIdInOrderByCreatedAtAsc(Collection<Long> messageIds);

    @Query("SELECT a.id, a.filename, a.content_type, a.size_bytes, a.created_at, "
            + "c.id AS conversation_id, c.type AS conversation_type, c.title AS conversation_title "
            + "FROM conversation_attachments a "
            + "JOIN conversation_messages m ON m.id = a.conversation_message_id "
            + "JOIN conversations c ON c.id = m.conversation_id "
            + "WHERE m.author_id = :ownerId AND a.deleted_at IS NULL "
            + "AND lower(a.filename) LIKE :pattern ESCAPE '!' "
            + "ORDER BY a.created_at DESC, a.id DESC "
            + "LIMIT :limit")
    List<UserConversationFileRow> findUploadedBy(Long ownerId, String pattern, int limit);

    @Query("SELECT COUNT(*) FROM conversation_attachments a "
            + "JOIN conversation_messages m ON m.id = a.conversation_message_id "
            + "WHERE m.author_id = :ownerId AND a.deleted_at IS NULL "
            + "AND lower(a.filename) LIKE :pattern ESCAPE '!'")
    long countUploadedBy(Long ownerId, String pattern);

    @Query("SELECT COALESCE(SUM(a.size_bytes), 0) FROM conversation_attachments a "
            + "JOIN conversation_messages m ON m.id = a.conversation_message_id "
            + "WHERE m.author_id = :ownerId AND a.deleted_at IS NULL")
    long sumBytesUploadedBy(Long ownerId);

    @Query("SELECT storage_key FROM conversation_attachments WHERE deleted_at IS NULL")
    List<String> findAllLiveStorageKeys();

    @Query("UPDATE conversation_attachments SET deleted_at = :at, deleted_by = :by, deleted_by_username = :byUsername "
            + "WHERE id = :id AND deleted_at IS NULL")
    long tombstone(Long id, Instant at, Long by, String byUsername);

    void deleteByConversationMessageIdIn(Collection<Long> messageIds);
}
