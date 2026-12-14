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

import ai.intellistream.chat.domain.Reminder;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.List;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ReminderRepository extends CrudRepository<Reminder, Long> {

    @Query("SELECT * FROM reminders WHERE fired_at IS NULL AND fire_at <= :now ORDER BY fire_at ASC LIMIT :limit FOR UPDATE SKIP LOCKED")
    List<Reminder> lockDueBatch(Instant now, int limit);

    @Query("UPDATE reminders SET fired_at = :at WHERE id = :id AND fired_at IS NULL")
    long markFired(Long id, Instant at);

    List<Reminder> findByCreatorIdAndFiredAtIsNullOrderByFireAtAsc(Long creatorId);
}
