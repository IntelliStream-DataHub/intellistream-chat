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

import ai.intellistream.chat.domain.SecretShare;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface SecretShareRepository extends CrudRepository<SecretShare, Long> {

    Optional<SecretShare> findByPublicId(String publicId);

    @Query("SELECT * FROM secret_shares WHERE public_id = :publicId FOR UPDATE")
    Optional<SecretShare> findByPublicIdForUpdate(String publicId);

    List<SecretShare> findByCreatorIdOrderByCreatedAtDesc(Long creatorId);

    @Query("SELECT * FROM secret_shares WHERE creator_id = :creatorId ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
    List<SecretShare> findPageByCreator(Long creatorId, int limit, long offset);

    @Query("SELECT * FROM secret_shares WHERE tenant_id = :tenantId AND creator_id = :creatorId "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
    List<SecretShare> findPageByTenantIdAndCreator(Long tenantId, Long creatorId, int limit, long offset);

    @Query("SELECT COUNT(*) FROM secret_shares WHERE creator_id = :creatorId "
            + "AND opened_at IS NULL AND revoked_at IS NULL AND expires_at > :now")
    long countWaitingByCreator(Long creatorId, Instant now);

    @Query("SELECT COUNT(*) FROM secret_shares WHERE tenant_id = :tenantId AND creator_id = :creatorId "
            + "AND opened_at IS NULL AND revoked_at IS NULL AND expires_at > :now")
    long countWaitingByTenantIdAndCreator(Long tenantId, Long creatorId, Instant now);

    @Query("UPDATE secret_shares SET payload = NULL, revoked_at = :revokedAt "
            + "WHERE id = :id AND opened_at IS NULL AND revoked_at IS NULL")
    long markRevoked(Long id, Instant revokedAt);

    @Query("UPDATE secret_shares SET payload = NULL, opened_at = :openedAt, "
            + "opened_by_id = :openedById, opened_by_name = :openedByName, "
            + "opened_ip = :openedIp, opened_client = :openedClient "
            + "WHERE id = :id AND opened_at IS NULL AND revoked_at IS NULL")
    long markOpened(Long id, Instant openedAt,
                    @org.jspecify.annotations.Nullable Long openedById,
                    @org.jspecify.annotations.Nullable String openedByName,
                    @org.jspecify.annotations.Nullable String openedIp,
                    @org.jspecify.annotations.Nullable String openedClient);

    @Query("UPDATE secret_shares SET payload = NULL WHERE payload IS NOT NULL AND expires_at <= :now")
    long clearExpiredPayloads(Instant now);

    @Query("DELETE FROM secret_shares WHERE (opened_at IS NOT NULL AND opened_at < :cutoff) "
            + "OR (revoked_at IS NOT NULL AND revoked_at < :cutoff) "
            + "OR (opened_at IS NULL AND revoked_at IS NULL AND expires_at < :cutoff)")
    long deleteEndedBefore(Instant cutoff);
}
