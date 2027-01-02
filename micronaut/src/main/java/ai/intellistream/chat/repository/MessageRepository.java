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

import ai.intellistream.chat.domain.Message;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface MessageRepository extends CrudRepository<Message, Long> {

    @Query("SELECT * FROM messages WHERE id = :id AND deleted_at IS NULL")
    Optional<Message> findLiveById(Long id);

    @Query("SELECT * FROM messages WHERE id = :id AND tenant_id = :tenantId AND deleted_at IS NULL")
    Optional<Message> findLiveByIdAndTenantId(Long id, Long tenantId);

    @Query("SELECT * FROM messages WHERE id = :id AND deleted_at IS NULL FOR UPDATE")
    Optional<Message> findByIdForUpdate(Long id);

    /** Tenant-scoped row lock so cross-tenant delete attempts never lock another tenant's row. */
    @Query("SELECT * FROM messages WHERE id = :id AND tenant_id = :tenantId AND deleted_at IS NULL FOR UPDATE")
    Optional<Message> findByIdAndTenantIdForUpdate(Long id, Long tenantId);

    @Query("SELECT * FROM messages WHERE id IN (:ids) AND deleted_at IS NULL")
    List<Message> findLiveByIdIn(Collection<Long> ids);

    /**
     * Locks every message row in a channel (including soft-deleted rows) in ascending id order
     * before channel destruction so concurrent {@code MessageService.delete} cannot deadlock.
     */
    @Query("SELECT id FROM messages WHERE channel_id = :channelId ORDER BY id FOR UPDATE")
    List<Long> lockIdsByChannel(Long channelId);

    /**
     * Locks thread replies in ascending id order before deleting a parent message so concurrent
     * parent/reply/file deletes serialize in {@code messages (by id) -> attachments (by id)} order.
     */
    @Query("SELECT id FROM messages WHERE parent_id = :parentId ORDER BY id FOR UPDATE")
    List<Long> lockReplyIdsByParentId(Long parentId);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND parent_id IS NULL AND deleted_at IS NULL "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<Message> findRecentTopLevel(Long channelId, int limit);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND parent_id IS NULL AND deleted_at IS NULL "
            + "AND created_at < :before ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<Message> findTopLevelBeforeTimestamp(Long channelId, Instant before, int limit);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND parent_id IS NULL AND deleted_at IS NULL "
            + "AND created_at > :after ORDER BY created_at ASC, id ASC LIMIT :limit")
    List<Message> findTopLevelAfterTimestamp(Long channelId, Instant after, int limit);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND parent_id IS NULL AND deleted_at IS NULL "
            + "AND (created_at < :beforeCreatedAt OR (created_at = :beforeCreatedAt AND id < :beforeId)) "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<Message> findTopLevelBefore(Long channelId, Instant beforeCreatedAt, Long beforeId, int limit);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND parent_id IS NULL AND deleted_at IS NULL "
            + "AND (created_at > :afterCreatedAt OR (created_at = :afterCreatedAt AND id > :afterId)) "
            + "ORDER BY created_at ASC, id ASC LIMIT :limit")
    List<Message> findTopLevelAfter(Long channelId, Instant afterCreatedAt, Long afterId, int limit);

    @Query("SELECT * FROM messages WHERE parent_id = :parentId AND deleted_at IS NULL "
            + "ORDER BY created_at ASC, id ASC")
    List<Message> findLiveReplies(Long parentId);

    @Query("SELECT COUNT(*) FROM messages WHERE parent_id = :parentId AND deleted_at IS NULL")
    long countLiveReplies(Long parentId);

    @Query("SELECT parent_id AS id, COUNT(*) AS cnt FROM messages "
            + "WHERE parent_id IN (:parentIds) AND deleted_at IS NULL GROUP BY parent_id")
    List<IdCountRow> countRepliesByParentIds(Collection<Long> parentIds);

    @Query("SELECT DISTINCT u.id AS user_id, u.username "
            + "FROM messages m JOIN users u ON u.id = m.author_id "
            + "WHERE (m.id = :parentId OR m.parent_id = :parentId) AND m.deleted_at IS NULL")
    List<UnmutedMemberRow> findThreadParticipants(Long parentId);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND pinned_at IS NOT NULL AND deleted_at IS NULL "
            + "ORDER BY pinned_at DESC, id DESC")
    List<Message> findLivePinned(Long channelId);

    @Query("SELECT COUNT(*) FROM messages WHERE channel_id = :channelId AND pinned_at IS NOT NULL AND deleted_at IS NULL")
    long countLivePinned(Long channelId);

    @Query("UPDATE messages SET body_markdown = :body, edited_at = :editedAt WHERE id = :id AND deleted_at IS NULL")
    long updateBody(Long id, String body, Instant editedAt);

    @Query("UPDATE messages SET pinned_at = :pinnedAt, pinned_by = :pinnedBy WHERE id = :id AND deleted_at IS NULL")
    long updatePin(Long id, @Nullable Instant pinnedAt, @Nullable Long pinnedBy);

    @Query("SELECT filename FROM attachments WHERE message_id = :messageId AND deleted_at IS NULL ORDER BY id ASC")
    List<String> findIndexFilenames(Long messageId);

    @Query("SELECT a.message_id, a.filename FROM attachments a "
            + "JOIN messages m ON m.id = a.message_id "
            + "WHERE a.message_id IN (:messageIds) AND a.deleted_at IS NULL AND m.deleted_at IS NULL "
            + "ORDER BY a.id ASC")
    List<MessageFilenameRow> findIndexFilenamesByIds(Collection<Long> messageIds);

    @Query("SELECT id FROM messages WHERE deleted_at IS NULL")
    List<Long> findAllLiveIds();

    @Query("SELECT COUNT(*) FROM messages WHERE deleted_at IS NULL")
    long countLive();

    @Query("SELECT m.id, m.tenant_id, m.channel_id AS container_id, u.username AS author, m.body_markdown "
            + "FROM messages m JOIN users u ON u.id = m.author_id "
            + "WHERE m.id > :afterId AND m.deleted_at IS NULL "
            + "ORDER BY m.id ASC LIMIT :limit")
    List<MessageIndexRow> findIndexRowsAfter(long afterId, int limit);

    @Query("SELECT m.id, m.tenant_id, m.channel_id AS container_id, u.username AS author, m.body_markdown "
            + "FROM messages m JOIN users u ON u.id = m.author_id "
            + "WHERE m.id IN (:ids) AND m.deleted_at IS NULL")
    List<MessageIndexRow> findIndexRowsByIds(Collection<Long> ids);

    @Query("SELECT m.id, m.tenant_id, m.channel_id AS container_id, u.username AS author, m.body_markdown "
            + "FROM messages m JOIN users u ON u.id = m.author_id "
            + "WHERE m.author_id = :authorId AND m.deleted_at IS NULL "
            + "ORDER BY m.id ASC")
    List<MessageIndexRow> findIndexRowsByAuthorId(Long authorId);

    @Query("SELECT msg.channel_id AS id, COUNT(*) AS cnt "
            + "FROM messages msg "
            + "LEFT JOIN channel_reads cr ON cr.channel_id = msg.channel_id AND cr.user_id = :userId "
            + "WHERE msg.channel_id IN (:channelIds) "
            + "AND msg.deleted_at IS NULL "
            + "AND msg.author_id <> :userId "
            + "AND msg.created_at > COALESCE(cr.last_read_at, '-infinity'::timestamptz) "
            + "GROUP BY msg.channel_id")
    List<IdCountRow> countUnreadPerChannel(Long userId, Collection<Long> channelIds);

    @Query("SELECT channel_id AS id, COUNT(*) AS cnt FROM messages "
            + "WHERE tenant_id = :tenantId AND parent_id IS NULL AND deleted_at IS NULL GROUP BY channel_id")
    List<IdCountRow> countTopLevelLivePerChannel(Long tenantId);

    @Query("SELECT * FROM messages WHERE id = :id")
    Optional<Message> findByIdIncludingDeleted(Long id);

    @Query("SELECT * FROM messages WHERE id = :id AND tenant_id = :tenantId")
    Optional<Message> findByIdAndTenantIdIncludingDeleted(Long id, Long tenantId);

    @Query("SELECT id FROM messages WHERE author_id = :authorId AND deleted_at IS NULL AND id > :afterId ORDER BY id ASC LIMIT :limit")
    List<Long> findLiveIdsByAuthorAfter(Long authorId, long afterId, int limit);

    @Query("SELECT id FROM messages WHERE author_id = :authorId AND deleted_at IS NOT NULL AND id > :afterId ORDER BY id ASC LIMIT :limit")
    List<Long> findDeletedIdsByAuthorAfter(Long authorId, long afterId, int limit);

    @Query("UPDATE messages SET deleted_at = :at, deleted_by = :by WHERE id IN (:ids) AND deleted_at IS NULL")
    long softDeleteByIds(Collection<Long> ids, Instant at, @Nullable Long by);

    @Query("UPDATE messages SET deleted_at = NULL, deleted_by = NULL WHERE id IN (:ids) AND deleted_at IS NOT NULL")
    long restoreByIds(Collection<Long> ids);

    @Query("SELECT m.id FROM messages m "
            + "WHERE m.deleted_at IS NOT NULL AND m.deleted_at < :cutoff "
            + "AND NOT EXISTS (SELECT 1 FROM messages r WHERE r.parent_id = m.id AND r.deleted_at IS NULL) "
            + "ORDER BY m.id ASC LIMIT :limit")
    List<Long> findPurgeableIds(Instant cutoff, int limit);

    @Query("SELECT m.id AS id, m.tenant_id AS tenant_id, m.parent_id AS parent_id, (m.deleted_at IS NULL) AS live, "
            + "(m.deleted_at IS NOT NULL AND m.deleted_at < :cutoff) AS eligible "
            + "FROM messages m WHERE m.id IN (:ids) OR m.parent_id IN (:ids) ORDER BY m.id ASC FOR UPDATE")
    List<ReplyLockRow> lockCandidatesAndReplies(Collection<Long> ids, Instant cutoff);

    @Query("UPDATE messages SET deleted_at = :at, deleted_by = :by WHERE id = :id AND deleted_at IS NULL")
    long softDelete(Long id, Instant at, Long by);

    long deleteByIdIn(Collection<Long> ids);
}
