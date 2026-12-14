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

    @Query("SELECT COUNT(*) FROM secret_shares WHERE creator_id = :creatorId "
            + "AND opened_at IS NULL AND revoked_at IS NULL AND expires_at > :now")
    long countWaitingByCreator(Long creatorId, Instant now);
}
