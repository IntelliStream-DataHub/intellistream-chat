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

    @Query("SELECT * FROM attachments WHERE id = :id FOR UPDATE")
    Optional<Attachment> findByIdForUpdate(Long id);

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

    @Query("UPDATE attachments SET deleted_at = :at, deleted_by = :by, deleted_by_username = :byUsername "
            + "WHERE id = :id AND deleted_at IS NULL")
    long tombstone(Long id, Instant at, Long by, String byUsername);

    void deleteByMessageIdIn(Collection<Long> messageIds);
}
