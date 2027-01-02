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

/**
 * Customer workspace backed by a Keycloak Organization in the shared realm.
 */
@MappedEntity("tenants")
public record Tenant(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("keycloak_org_id") String keycloakOrgId,
        String slug,
        String name,
        @Nullable String domain,
        boolean active,
        @MappedProperty("created_at") Instant createdAt,
        @MappedProperty("updated_at") Instant updatedAt
) {

    public static final long DEFAULT_TENANT_ID = 1L;
    public static final String DEFAULT_KEYCLOAK_ORG_ID = "default";
    public static final String DEFAULT_SLUG = "default";

    public static Tenant createNew(String keycloakOrgId, String slug, String name, @Nullable String domain) {
        Instant now = Instant.now();
        return new Tenant(null, keycloakOrgId, slug, name, domain, true, now, now);
    }
}
