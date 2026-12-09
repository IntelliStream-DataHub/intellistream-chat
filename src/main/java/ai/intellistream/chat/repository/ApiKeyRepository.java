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

import ai.intellistream.chat.domain.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ApiKeyRepository extends JpaRepository<ApiKey, Long> {

    @Query("""
            select k from ApiKey k
            join fetch k.user
            where k.keyHash = :keyHash
            """)
    Optional<ApiKey> findByKeyHashWithUser(@Param("keyHash") String keyHash);

    @Query("""
            select k from ApiKey k
            where k.user.id = :userId
            order by k.createdAt desc, k.id desc
            """)
    List<ApiKey> findAllByUserIdOrderByCreatedAtDesc(@Param("userId") Long userId);

    @Query("""
            select count(k) from ApiKey k
            where k.user.id = :userId
              and k.revokedAt is null
              and k.expiresAt > :now
            """)
    long countActiveByUserId(@Param("userId") Long userId, @Param("now") Instant now);

    Optional<ApiKey> findByIdAndUserId(Long id, Long userId);

    @Modifying(flushAutomatically = true)
    @Query("""
            update ApiKey k
               set k.lastUsedAt = :at
             where k.id = :id
               and (k.lastUsedAt is null or k.lastUsedAt < :staleBefore)
            """)
    int touchLastUsed(@Param("id") Long id,
                      @Param("at") Instant at,
                      @Param("staleBefore") Instant staleBefore);

    /** Revoke every active key belonging to a user (e.g. on account suspension). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ApiKey k
               set k.revokedAt = :at
             where k.user.id = :userId
               and k.revokedAt is null
            """)
    int revokeAllForUser(@Param("userId") Long userId, @Param("at") Instant at);
}
