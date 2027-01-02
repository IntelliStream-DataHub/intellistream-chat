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

import ai.intellistream.chat.domain.AdminAudit;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.util.List;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface AdminAuditRepository extends CrudRepository<AdminAudit, Long> {

    @Query("SELECT * FROM admin_audit WHERE tenant_id = :tenantId ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<AdminAudit> findRecent(Long tenantId, int limit);

    @Query("SELECT * FROM admin_audit WHERE tenant_id = :tenantId ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
    List<AdminAudit> findRecentPaged(Long tenantId, int limit, int offset);

    @Query("SELECT * FROM admin_audit WHERE tenant_id = :tenantId AND target_user = :targetUser "
            + "ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
    List<AdminAudit> findByTargetUserPaged(Long tenantId, Long targetUser, int limit, int offset);
}
