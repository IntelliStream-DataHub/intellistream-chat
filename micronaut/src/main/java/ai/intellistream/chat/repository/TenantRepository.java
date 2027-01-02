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

import ai.intellistream.chat.domain.Tenant;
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
public interface TenantRepository extends CrudRepository<Tenant, Long> {

    Optional<Tenant> findByKeycloakOrgId(String keycloakOrgId);

    List<Tenant> findByKeycloakOrgIdIn(Collection<String> keycloakOrgIds);

    @Query("SELECT * FROM tenants WHERE lower(slug) = lower(:slug)")
    Optional<Tenant> findBySlugIgnoreCase(String slug);

    @Query("SELECT * FROM tenants WHERE domain IS NOT NULL AND lower(domain) = lower(:domain) ORDER BY id ASC")
    List<Tenant> findAllByDomainIgnoreCase(String domain);

    @Query("SELECT * FROM tenants WHERE active = true ORDER BY name ASC, id ASC")
    List<Tenant> findAllActive();

    @Query("INSERT INTO tenants (keycloak_org_id, slug, name, domain, active, created_at, updated_at) "
            + "VALUES (:keycloakOrgId, :slug, :name, :domain, true, :now, :now) "
            + "ON CONFLICT DO NOTHING")
    long insertIgnore(String keycloakOrgId, String slug, String name, @Nullable String domain, Instant now);

    @Query("UPDATE tenants SET slug = :slug, name = :name, domain = :domain, active = :active, "
            + "updated_at = :updatedAt WHERE id = :id")
    long updateMetadata(Long id, String slug, String name, @Nullable String domain,
                        boolean active, Instant updatedAt);

    @Query("UPDATE tenants SET keycloak_org_id = :keycloakOrgId, slug = :slug, name = :name, "
            + "domain = :domain, updated_at = :updatedAt WHERE id = :id")
    long relinkKeycloakOrg(Long id, String keycloakOrgId, String slug, String name,
                           @Nullable String domain, Instant updatedAt);
}
