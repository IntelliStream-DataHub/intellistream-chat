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

package ai.intellistream.chat.domain;

import io.micronaut.data.annotation.GeneratedValue;
import io.micronaut.data.annotation.Id;
import io.micronaut.data.annotation.MappedEntity;
import io.micronaut.data.annotation.MappedProperty;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@MappedEntity("api_keys")
public record ApiKey(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("user_id") Long userId,
        String name,
        @MappedProperty("key_prefix") String keyPrefix,
        @MappedProperty("key_hash") String keyHash,
        @MappedProperty("created_at") Instant createdAt,
        @MappedProperty("expires_at") Instant expiresAt,
        @MappedProperty("last_used_at") @Nullable Instant lastUsedAt,
        @MappedProperty("revoked_at") @Nullable Instant revokedAt
) {

    public static ApiKey createNew(Long tenantId, Long userId, String name, String keyPrefix,
                                   String keyHash, Instant expiresAt) {
        return new ApiKey(null, tenantId, userId, name, keyPrefix, keyHash, Instant.now(), expiresAt, null, null);
    }

    public boolean isActiveAt(Instant now) {
        return revokedAt == null && expiresAt.isAfter(now);
    }
}
