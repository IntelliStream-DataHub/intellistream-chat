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

@MappedEntity("secret_shares")
public record SecretShare(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("public_id") String publicId,
        @MappedProperty("creator_id") Long creatorId,
        @Nullable String label,
        @Nullable byte[] payload,
        @MappedProperty("verifier_hash") byte[] verifierHash,
        SecretAudience audience,
        @MappedProperty("created_at") Instant createdAt,
        @MappedProperty("expires_at") Instant expiresAt,
        @MappedProperty("opened_at") @Nullable Instant openedAt,
        @MappedProperty("opened_by_id") @Nullable Long openedById,
        @MappedProperty("opened_by_name") @Nullable String openedByName,
        @MappedProperty("opened_ip") @Nullable String openedIp,
        @MappedProperty("opened_client") @Nullable String openedClient,
        @MappedProperty("revoked_at") @Nullable Instant revokedAt
) {

    public static SecretShare createNew(String publicId, Long creatorId, @Nullable String label,
                                        byte[] payload, byte[] verifierHash,
                                        SecretAudience audience, Instant expiresAt) {
        return new SecretShare(null, publicId, creatorId, label, payload, verifierHash,
                audience, Instant.now(), expiresAt, null, null, null, null, null, null);
    }
}
