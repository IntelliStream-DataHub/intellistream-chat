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

import ai.intellistream.chat.domain.UserPresence;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface UserPresenceRepository extends CrudRepository<UserPresence, Long> {

    List<UserPresence> findByUserIdIn(Collection<Long> userIds);

    @Query("SELECT * FROM user_presence WHERE user_id = :userId FOR UPDATE")
    Optional<UserPresence> findByUserIdForUpdate(Long userId);

    @Query("INSERT INTO user_presence (user_id, updated_at) VALUES (:userId, :updatedAt) ON CONFLICT (user_id) DO NOTHING")
    void insertRowIgnore(Long userId, Instant updatedAt);
}
