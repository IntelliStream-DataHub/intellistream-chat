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

package ai.intellistream.chat.web.dto;

import ai.intellistream.chat.domain.ApiKey;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@Serdeable
public record ApiKeyDto(
        Long id,
        String name,
        String keyPrefix,
        Instant createdAt,
        @Nullable Instant expiresAt,
        @Nullable Instant lastUsedAt,
        @Nullable Instant revokedAt,
        String status
) {
    public static ApiKeyDto from(ApiKey key, Instant now) {
        String status;
        if (key.revokedAt() != null) {
            status = "REVOKED";
        } else if (key.expiresAt() != null && !key.expiresAt().isAfter(now)) {
            status = "EXPIRED";
        } else {
            status = "ACTIVE";
        }
        return new ApiKeyDto(
                key.id(),
                key.name(),
                key.keyPrefix(),
                key.createdAt(),
                key.expiresAt(),
                key.lastUsedAt(),
                key.revokedAt(),
                status);
    }
}
