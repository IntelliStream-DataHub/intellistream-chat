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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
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
public interface ChannelRepository extends CrudRepository<Channel, Long> {

    Optional<Channel> findBySlug(String slug);

    List<Channel> findByIdIn(Collection<Long> ids);

    List<Channel> findByTypeOrderByNameAsc(ChannelType type);

    @Query("SELECT * FROM channels WHERE type = :type AND archived_at IS NULL ORDER BY name ASC")
    List<Channel> findAllLiveByTypeOrderByNameAsc(ChannelType type);

    @Query("SELECT * FROM channels WHERE archived_at IS NOT NULL ORDER BY archived_at DESC, id DESC")
    List<Channel> findAllArchivedOrderByArchivedAtDesc();

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE slug = :slug AND id <> :excludeId)")
    boolean existsBySlugAndIdNot(String slug, Long excludeId);

    @Query("UPDATE channels SET slug = :slug, name = :name, description = :description WHERE id = :id")
    long renameById(Long id, String slug, String name, @Nullable String description);

    @Query("UPDATE channels SET archived_at = :archivedAt, archived_by = :archivedBy, "
            + "archived_by_username = :archivedByUsername WHERE id = :id")
    long setArchivedById(Long id, @Nullable Instant archivedAt, @Nullable Long archivedBy,
                         @Nullable String archivedByUsername);

    @Query("SELECT c.id, c.slug, c.name, c.description, COUNT(cm.id) AS member_count "
            + "FROM channels c "
            + "LEFT JOIN channel_members cm ON cm.channel_id = c.id "
            + "WHERE c.type = 'PUBLIC' AND c.archived_at IS NULL "
            + "GROUP BY c.id, c.slug, c.name, c.description "
            + "ORDER BY member_count DESC, lower(c.name) ASC, c.id ASC "
            + "LIMIT :limit")
    List<ChannelBrowseRow> findLargestPublic(int limit);

    @Query("SELECT c.* FROM channels c "
            + "WHERE c.archived_at IS NULL "
            + "AND (lower(c.name) LIKE :pattern ESCAPE '\\' OR lower(c.slug) LIKE :pattern ESCAPE '\\') "
            + "AND (c.type = 'PUBLIC' OR EXISTS ("
            + "  SELECT 1 FROM channel_members cm WHERE cm.channel_id = c.id AND cm.user_id = :userId)) "
            + "ORDER BY lower(c.name) ASC, c.id ASC "
            + "LIMIT :limit")
    List<Channel> searchVisibleTo(String pattern, Long userId, int limit);

    /**
     * Takes a full row-level {@code FOR UPDATE} lock on {@code channels} so concurrent message
     * {@code INSERT}s (which take {@code FOR KEY SHARE} on the referenced channel row) serialize
     * against channel destruction.
     */
    @Query("SELECT id FROM channels WHERE id = :id FOR UPDATE")
    Optional<Long> lockById(Long id);

    @Query("DELETE FROM channels WHERE id = :id")
    long deleteChannelById(Long id);

    @Query("SELECT id FROM channels WHERE type = :type")
    List<Long> findIdsByType(ChannelType type);

    @Query("SELECT * FROM channels WHERE lower(slug) = lower(:name) OR lower(name) = lower(:name) "
            + "ORDER BY id ASC LIMIT 1")
    Optional<Channel> findFirstBySlugOrNameIgnoreCase(String name);
}
