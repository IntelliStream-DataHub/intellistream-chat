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

    Optional<Channel> findByIdAndTenantId(Long id, Long tenantId);

    @Query("SELECT * FROM channels WHERE tenant_id = :tenantId AND lower(slug) = lower(:slug)")
    Optional<Channel> findByTenantIdAndSlug(Long tenantId, String slug);

    List<Channel> findByTenantIdOrderByNameAsc(Long tenantId);

    List<Channel> findByIdIn(Collection<Long> ids);

    List<Channel> findByTenantIdAndIdIn(Long tenantId, Collection<Long> ids);

    List<Channel> findByTenantIdAndTypeOrderByNameAsc(Long tenantId, ChannelType type);

    @Query("SELECT * FROM channels WHERE tenant_id = :tenantId AND type = :type AND archived_at IS NULL ORDER BY name ASC")
    List<Channel> findAllLiveByTenantIdAndTypeOrderByNameAsc(Long tenantId, ChannelType type);

    @Query("SELECT * FROM channels WHERE tenant_id = :tenantId AND archived_at IS NOT NULL ORDER BY archived_at DESC, id DESC")
    List<Channel> findAllArchivedByTenantIdOrderByArchivedAtDesc(Long tenantId);

    @Query("SELECT EXISTS(SELECT 1 FROM channels WHERE tenant_id = :tenantId AND lower(slug) = lower(:slug) AND id <> :excludeId)")
    boolean existsByTenantIdAndSlugAndIdNot(Long tenantId, String slug, Long excludeId);

    @Query("UPDATE channels SET slug = :slug, name = :name, description = :description WHERE id = :id")
    long renameById(Long id, String slug, String name, @Nullable String description);

    @Query("UPDATE channels SET archived_at = :archivedAt, archived_by = :archivedBy, "
            + "archived_by_username = :archivedByUsername WHERE id = :id")
    long setArchivedById(Long id, @Nullable Instant archivedAt, @Nullable Long archivedBy,
                         @Nullable String archivedByUsername);

    @Query("SELECT c.id, c.slug, c.name, c.description, COUNT(cm.id) AS member_count "
            + "FROM channels c "
            + "LEFT JOIN channel_members cm ON cm.channel_id = c.id "
            + "WHERE c.tenant_id = :tenantId AND c.type = 'PUBLIC' AND c.archived_at IS NULL "
            + "GROUP BY c.id, c.slug, c.name, c.description "
            + "ORDER BY member_count DESC, lower(c.name) ASC, c.id ASC "
            + "LIMIT :limit")
    List<ChannelBrowseRow> findLargestPublic(Long tenantId, int limit);

    @Query("SELECT c.* FROM channels c "
            + "WHERE c.tenant_id = :tenantId AND c.archived_at IS NULL "
            + "AND (lower(c.name) LIKE :pattern ESCAPE '\\' OR lower(c.slug) LIKE :pattern ESCAPE '\\') "
            + "AND (c.type = 'PUBLIC' OR EXISTS ("
            + "  SELECT 1 FROM channel_members cm WHERE cm.channel_id = c.id AND cm.user_id = :userId)) "
            + "ORDER BY lower(c.name) ASC, c.id ASC "
            + "LIMIT :limit")
    List<Channel> searchVisibleTo(Long tenantId, String pattern, Long userId, int limit);

    /**
     * Takes a full row-level {@code FOR UPDATE} lock on {@code channels} so concurrent message
     * {@code INSERT}s (which take {@code FOR KEY SHARE} on the referenced channel row) serialize
     * against channel destruction.
     */
    @Query("SELECT id FROM channels WHERE id = :id FOR UPDATE")
    Optional<Long> lockById(Long id);

    @Query("SELECT id FROM channels WHERE id = :id AND tenant_id = :tenantId FOR UPDATE")
    Optional<Long> lockByIdAndTenantId(Long id, Long tenantId);

    @Query("DELETE FROM channels WHERE id = :id")
    long deleteChannelById(Long id);

    @Query("SELECT id FROM channels WHERE tenant_id = :tenantId AND type = :type")
    List<Long> findIdsByTenantIdAndType(Long tenantId, ChannelType type);

    @Query("SELECT * FROM channels WHERE tenant_id = :tenantId "
            + "AND (lower(slug) = lower(:name) OR lower(name) = lower(:name)) "
            + "ORDER BY id ASC LIMIT 1")
    Optional<Channel> findFirstByTenantIdAndSlugOrNameIgnoreCase(Long tenantId, String name);
}
