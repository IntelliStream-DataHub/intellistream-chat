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

import ai.intellistream.chat.domain.User;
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
public interface UserRepository extends CrudRepository<User, Long> {

    Optional<User> findBySubject(String subject);

    Optional<User> findByUsername(String username);

    Optional<User> findByUsernameIgnoreCase(String username);

    List<User> findByEmailIgnoreCase(String email);

    List<User> findByIdIn(Collection<Long> ids);

    List<User> findByUsernameIn(Collection<String> usernames);

    @Query("SELECT id FROM users WHERE suspended_at IS NOT NULL")
    List<Long> findSuspendedIds();

    @Query("SELECT * FROM users WHERE id = :id FOR UPDATE")
    Optional<User> findByIdForUpdate(Long id);

    @Query("INSERT INTO users (subject, username, email, email_verified, display_name, admin, created_at) "
            + "VALUES (:subject, :username, :email, :emailVerified, :displayName, :admin, :createdAt) "
            + "ON CONFLICT DO NOTHING")
    void insertIgnore(String subject, String username, @Nullable String email, boolean emailVerified,
                      @Nullable String displayName, boolean admin, Instant createdAt);

    @Query("UPDATE users SET subject = :subject, username = :username, email = :email, "
            + "email_verified = :emailVerified, display_name = :displayName, admin = :admin "
            + "WHERE id = :id")
    void updateIdentity(Long id, String subject, String username, @Nullable String email,
                        boolean emailVerified, @Nullable String displayName, boolean admin);

    @Query("UPDATE users SET last_active_at = :at WHERE id = :id")
    void touchLastActive(Long id, Instant at);

    @Query("SELECT * FROM users WHERE lower(username) IN (:lowerUsernames)")
    List<User> findByLowerUsernameIn(Collection<String> lowerUsernames);

    @Query("UPDATE users SET suspended_at = :suspendedAt, suspension_note = :note, suspended_by = :suspendedBy "
            + "WHERE id = :id")
    void updateSuspension(Long id, @Nullable Instant suspendedAt, @Nullable String note, @Nullable Long suspendedBy);
}
