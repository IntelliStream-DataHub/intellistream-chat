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

import ai.intellistream.chat.domain.Conversation;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ConversationRepository extends CrudRepository<Conversation, Long> {

    Optional<Conversation> findByIdAndTenantId(Long id, Long tenantId);

    Optional<Conversation> findByTenantIdAndDmKey(Long tenantId, String dmKey);

    List<Conversation> findByIdIn(Collection<Long> ids);

    List<Conversation> findByTenantIdAndIdIn(Long tenantId, Collection<Long> ids);

    @Query("INSERT INTO conversations (tenant_id, type, title, dm_key, created_by, created_at) "
            + "VALUES (:tenantId, 'DIRECT', NULL, :dmKey, :createdBy, :createdAt) "
            + "ON CONFLICT (tenant_id, dm_key) DO NOTHING")
    void insertDirectIgnore(Long tenantId, String dmKey, Long createdBy, Instant createdAt);

    @Query("SELECT * FROM conversations WHERE id = :id FOR UPDATE")
    Optional<Conversation> findByIdForUpdate(Long id);
}
