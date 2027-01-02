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

import ai.intellistream.chat.domain.Attachment;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface AttachmentRepository extends CrudRepository<Attachment, Long> {

    Optional<Attachment> findByIdAndTenantId(Long id, Long tenantId);

    @Query("SELECT * FROM attachments WHERE id = :id FOR UPDATE")
    Optional<Attachment> findByIdForUpdate(Long id);

    @Query("SELECT * FROM attachments WHERE id = :id AND tenant_id = :tenantId FOR UPDATE")
    Optional<Attachment> findByIdAndTenantIdForUpdate(Long id, Long tenantId);

    @Query("SELECT a.id FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE m.channel_id = :channelId ORDER BY a.id FOR UPDATE OF a")
    List<Long> lockByChannel(Long channelId);

    /** Caller must pass a non-empty {@code messageIds} collection. */
    @Query("SELECT id FROM attachments WHERE message_id IN (:messageIds) ORDER BY id FOR UPDATE")
    List<Long> lockByMessageIds(Collection<Long> messageIds);

    /**
     * Locks attachments belonging to the given messages <em>and any thread replies under them</em>
     * in ascending id order. Caller must pass a non-empty {@code messageIds} collection.
     */
    @Query("SELECT a.id FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE m.id IN (:messageIds) OR m.parent_id IN (:messageIds) ORDER BY a.id FOR UPDATE OF a")
    List<Long> lockByMessageIdsIncludingReplies(Collection<Long> messageIds);

    @Query("SELECT a.id AS attachment_id, m.author_id AS author_id, a.size_bytes AS size_bytes, a.storage_key AS storage_key "
            + "FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE m.channel_id = :channelId AND a.deleted_at IS NULL ORDER BY a.id")
    List<AttachmentCreditRow> findLiveCreditsByChannel(Long channelId);

    /** Caller must pass a non-empty {@code messageIds} collection. */
    @Query("SELECT a.id AS attachment_id, m.author_id AS author_id, a.size_bytes AS size_bytes, a.storage_key AS storage_key "
            + "FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE a.message_id IN (:messageIds) AND a.deleted_at IS NULL ORDER BY a.id")
    List<AttachmentCreditRow> findLiveCreditsByMessageIds(Collection<Long> messageIds);

    /**
     * Returns live attachment credits for the given messages <em>and any thread replies under them</em>.
     * Caller must pass a non-empty {@code messageIds} collection.
     */
    @Query("SELECT a.id AS attachment_id, m.author_id AS author_id, a.size_bytes AS size_bytes, a.storage_key AS storage_key "
            + "FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE (m.id IN (:messageIds) OR m.parent_id IN (:messageIds)) AND a.deleted_at IS NULL ORDER BY a.id")
    List<AttachmentCreditRow> findLiveCreditsByMessageIdsIncludingReplies(Collection<Long> messageIds);

    List<Attachment> findByMessageIdAndDeletedAtIsNullOrderByCreatedAtAsc(Long messageId);

    @Query("SELECT * FROM attachments WHERE message_id = :messageId ORDER BY created_at ASC, id ASC")
    List<Attachment> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    @Query("SELECT * FROM attachments WHERE message_id IN (:messageIds) ORDER BY created_at ASC, id ASC")
    List<Attachment> findByMessageIdInOrderByCreatedAtAsc(Collection<Long> messageIds);

    @Query("SELECT a.id, a.filename, a.content_type, a.size_bytes, a.created_at, "
            + "m.id AS message_id, m.parent_id, "
            + "u.username AS uploader_username, u.display_name AS uploader_display_name, "
            + "u.avatar_storage_key AS uploader_avatar_key, u.avatar_updated_at AS uploader_avatar_updated_at "
            + "FROM attachments a "
            + "JOIN messages m ON m.id = a.message_id "
            + "JOIN users u ON u.id = m.author_id "
            + "WHERE m.channel_id = :channelId "
            + "AND a.deleted_at IS NULL AND m.deleted_at IS NULL "
            + "AND lower(a.filename) LIKE :pattern ESCAPE '!' "
            + "ORDER BY a.created_at DESC, a.id DESC "
            + "LIMIT :limit OFFSET :offset")
    List<ChannelFileRow> findLiveInChannel(Long channelId, String pattern, int limit, long offset);

    @Query("SELECT COUNT(*) FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE m.channel_id = :channelId AND a.deleted_at IS NULL AND m.deleted_at IS NULL "
            + "AND lower(a.filename) LIKE :pattern ESCAPE '!'")
    long countLiveInChannel(Long channelId, String pattern);

    @Query("SELECT a.id, a.filename, a.content_type, a.size_bytes, a.created_at, "
            + "m.id AS message_id, m.parent_id, m.deleted_at AS message_deleted_at, "
            + "c.id AS channel_id, c.name AS channel_name "
            + "FROM attachments a "
            + "JOIN messages m ON m.id = a.message_id "
            + "JOIN channels c ON c.id = m.channel_id "
            + "WHERE m.author_id = :ownerId AND a.deleted_at IS NULL "
            + "AND lower(a.filename) LIKE :pattern ESCAPE '!' "
            + "ORDER BY a.created_at DESC, a.id DESC "
            + "LIMIT :limit")
    List<UserChannelFileRow> findUploadedBy(Long ownerId, String pattern, int limit);

    @Query("SELECT COUNT(*) FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE m.author_id = :ownerId AND a.deleted_at IS NULL "
            + "AND lower(a.filename) LIKE :pattern ESCAPE '!'")
    long countUploadedBy(Long ownerId, String pattern);

    @Query("SELECT COALESCE(SUM(a.size_bytes), 0) FROM attachments a JOIN messages m ON m.id = a.message_id "
            + "WHERE m.author_id = :ownerId AND a.deleted_at IS NULL")
    long sumBytesUploadedBy(Long ownerId);

    @Query("SELECT storage_key FROM attachments WHERE deleted_at IS NULL")
    List<String> findAllLiveStorageKeys();

    @Query("UPDATE attachments SET deleted_at = :at, deleted_by = :by, deleted_by_username = :byUsername "
            + "WHERE id = :id AND deleted_at IS NULL")
    long tombstone(Long id, Instant at, Long by, String byUsername);

    void deleteByMessageIdIn(Collection<Long> messageIds);
}
