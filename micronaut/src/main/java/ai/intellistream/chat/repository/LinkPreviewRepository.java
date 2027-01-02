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

import ai.intellistream.chat.domain.LinkPreview;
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
public interface LinkPreviewRepository extends CrudRepository<LinkPreview, Long> {

    Optional<LinkPreview> findByTenantIdAndUrlHash(Long tenantId, String urlHash);

    List<LinkPreview> findByTenantIdAndUrlHashIn(Long tenantId, Collection<String> urlHashes);

    Optional<LinkPreview> findByTenantIdAndImageKey(Long tenantId, String imageKey);

    @Query("SELECT image_key FROM link_previews WHERE image_key IS NOT NULL")
    List<String> findAllImageKeys();

    @Query("SELECT tenant_id, image_key FROM link_previews WHERE image_key IS NOT NULL")
    List<LinkPreviewImageRow> findAllTenantImageKeys();

    @Query("SELECT * FROM link_previews WHERE last_seen_at < :cutoff ORDER BY last_seen_at ASC LIMIT :limit")
    List<LinkPreview> findStaleBefore(Instant cutoff, int limit);

    @Query("UPDATE link_previews SET last_seen_at = :at WHERE id = :id")
    long touchLastSeen(Long id, Instant at);

    @Query("INSERT INTO link_previews (tenant_id, url_hash, url, status, title, description, site_name, image_key, image_content_type, fetched_at, last_seen_at) "
            + "VALUES (:tenantId, :urlHash, :url, :status, :title, :description, :siteName, :imageKey, :imageContentType, :fetchedAt, :lastSeenAt) "
            + "ON CONFLICT (tenant_id, url_hash) DO UPDATE SET "
            + "status = EXCLUDED.status, title = EXCLUDED.title, description = EXCLUDED.description, "
            + "site_name = EXCLUDED.site_name, image_key = EXCLUDED.image_key, "
            + "image_content_type = EXCLUDED.image_content_type, fetched_at = EXCLUDED.fetched_at, "
            + "last_seen_at = EXCLUDED.last_seen_at")
    void upsert(Long tenantId, String urlHash, String url, LinkPreview.Status status,
                @Nullable String title, @Nullable String description, @Nullable String siteName,
                @Nullable String imageKey, @Nullable String imageContentType,
                Instant fetchedAt, Instant lastSeenAt);

    void deleteByIdIn(Collection<Long> ids);
}
