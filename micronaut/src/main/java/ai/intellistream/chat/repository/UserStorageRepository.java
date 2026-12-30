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

import ai.intellistream.chat.domain.UserStorage;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface UserStorageRepository extends CrudRepository<UserStorage, Long> {

    Optional<UserStorage> findByUserId(Long userId);

    List<UserStorage> findByUserIdIn(Collection<Long> userIds);

    @Query("SELECT COALESCE(SUM(bytes_used), 0) FROM user_storage")
    long totalBytesUsed();

    @Query("SELECT * FROM user_storage ORDER BY bytes_used DESC, user_id ASC LIMIT :limit")
    List<UserStorage> findTopUsers(int limit);

    @Query("INSERT INTO user_storage (user_id, bytes_used, quota_bytes, updated_at) "
            + "VALUES (:userId, 0, NULL, :now) ON CONFLICT (user_id) DO NOTHING")
    void ensureRow(Long userId, Instant now);

    @Query("SELECT * FROM user_storage WHERE user_id = :userId FOR UPDATE")
    Optional<UserStorage> findByUserIdForUpdate(Long userId);

    /**
     * Atomically creates the storage row if absent and applies a signed byte delta, floored at 0
     * so neither concurrent deletes nor a first-time upload can ever violate {@code ck_user_storage_nonneg}
     * or silently update 0 rows.
     */
    @Query("INSERT INTO user_storage (user_id, bytes_used, quota_bytes, updated_at) "
            + "VALUES (:userId, GREATEST(:delta, 0), NULL, :now) "
            + "ON CONFLICT (user_id) DO UPDATE "
            + "SET bytes_used = GREATEST(user_storage.bytes_used + :delta, 0), updated_at = :now")
    void addBytes(Long userId, long delta, Instant now);

    @Query("INSERT INTO user_storage (user_id, bytes_used, quota_bytes, updated_at) "
            + "VALUES (:userId, 0, :quotaBytes, :now) "
            + "ON CONFLICT (user_id) DO UPDATE "
            + "SET quota_bytes = :quotaBytes, updated_at = :now")
    void upsertQuota(Long userId, @Nullable Long quotaBytes, Instant now);

    @Query("UPDATE user_storage SET bytes_used = GREATEST(bytes_used - :delta, 0), updated_at = :now "
            + "WHERE user_id = :userId")
    long releaseBytes(Long userId, long delta, Instant now);
}
