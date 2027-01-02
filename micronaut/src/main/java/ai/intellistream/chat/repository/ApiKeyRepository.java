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

import ai.intellistream.chat.domain.ApiKey;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ApiKeyRepository extends CrudRepository<ApiKey, Long> {

    Optional<ApiKey> findByKeyHash(String keyHash);

    List<ApiKey> findByUserIdOrderByCreatedAtDesc(Long userId);

    List<ApiKey> findByTenantIdAndUserIdOrderByCreatedAtDesc(Long tenantId, Long userId);

    @Query("SELECT COUNT(*) FROM api_keys WHERE user_id = :userId AND revoked_at IS NULL AND expires_at > :now")
    long countActiveByUserId(Long userId, Instant now);

    @Query("SELECT COUNT(*) FROM api_keys WHERE tenant_id = :tenantId AND user_id = :userId "
            + "AND revoked_at IS NULL AND expires_at > :now")
    long countActiveByTenantIdAndUserId(Long tenantId, Long userId, Instant now);

    @Query("UPDATE api_keys SET last_used_at = :at WHERE id = :id")
    void touchLastUsed(Long id, Instant at);

    @Query("UPDATE api_keys SET revoked_at = :at WHERE id = :id AND user_id = :userId AND revoked_at IS NULL")
    long revoke(Long id, Long userId, Instant at);

    @Query("UPDATE api_keys SET revoked_at = :at WHERE id = :id AND tenant_id = :tenantId "
            + "AND user_id = :userId AND revoked_at IS NULL")
    long revokeForTenant(Long id, Long tenantId, Long userId, Instant at);

    @Query("UPDATE api_keys SET revoked_at = :at WHERE user_id = :userId AND revoked_at IS NULL")
    long revokeAllForUser(Long userId, Instant at);

    @Query("UPDATE api_keys SET revoked_at = :at WHERE tenant_id = :tenantId AND user_id = :userId AND revoked_at IS NULL")
    long revokeAllForTenantUser(Long tenantId, Long userId, Instant at);
}
