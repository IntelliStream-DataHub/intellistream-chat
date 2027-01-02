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

import ai.intellistream.chat.domain.Poll;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface PollRepository extends CrudRepository<Poll, Long> {

    Optional<Poll> findByIdAndTenantId(Long id, Long tenantId);

    Optional<Poll> findByMessageId(Long messageId);

    @Query("SELECT * FROM polls WHERE id = :id FOR UPDATE")
    Optional<Poll> findByIdForUpdate(Long id);

    @Query("SELECT * FROM polls WHERE id = :id AND tenant_id = :tenantId FOR UPDATE")
    Optional<Poll> findByIdAndTenantIdForUpdate(Long id, Long tenantId);

    @Query("SELECT * FROM polls WHERE message_id = :messageId FOR UPDATE")
    Optional<Poll> findByMessageIdForUpdate(Long messageId);

    List<Poll> findByMessageIdIn(Collection<Long> messageIds);

    @Query("UPDATE polls SET question = :question WHERE id = :id")
    long updateQuestion(Long id, String question);
}
