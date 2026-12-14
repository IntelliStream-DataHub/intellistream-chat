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

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface MessageRepository extends CrudRepository<Message, Long> {

    @Query("SELECT * FROM messages WHERE id = :id AND deleted_at IS NULL")
    Optional<Message> findLiveById(Long id);

    @Query("SELECT * FROM messages WHERE id = :id AND deleted_at IS NULL FOR UPDATE")
    Optional<Message> findByIdForUpdate(Long id);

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
            + "AND (created_at < :beforeCreatedAt OR (created_at = :beforeCreatedAt AND id < :beforeId)) "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<Message> findTopLevelBefore(Long channelId, Instant beforeCreatedAt, Long beforeId, int limit);

    @Query("SELECT * FROM messages WHERE parent_id = :parentId AND deleted_at IS NULL "
            + "ORDER BY created_at ASC, id ASC")
    List<Message> findLiveReplies(Long parentId);

    @Query("SELECT * FROM messages WHERE channel_id = :channelId AND pinned_at IS NOT NULL AND deleted_at IS NULL "
            + "ORDER BY pinned_at DESC, id DESC")
    List<Message> findLivePinned(Long channelId);

    @Query("UPDATE messages SET deleted_at = :at, deleted_by = :by WHERE id = :id AND deleted_at IS NULL")
    long softDelete(Long id, Instant at, Long by);

    void deleteByIdIn(Collection<Long> ids);
}
