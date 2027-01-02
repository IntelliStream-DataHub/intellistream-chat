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

import ai.intellistream.chat.domain.AppSettings;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface AppSettingsRepository extends CrudRepository<AppSettings, Long> {

    @Query("SELECT * FROM app_settings WHERE tenant_id = :tenantId FOR UPDATE")
    Optional<AppSettings> findByTenantIdForUpdate(Long tenantId);

    @Query("INSERT INTO app_settings (tenant_id, title, updated_at) "
            + "VALUES (:tenantId, :title, :updatedAt) "
            + "ON CONFLICT (tenant_id) DO NOTHING")
    void insertIgnore(Long tenantId, String title, Instant updatedAt);

    @Query("SELECT logo_path FROM app_settings WHERE logo_path IS NOT NULL")
    List<String> findAllLogoPaths();
}
