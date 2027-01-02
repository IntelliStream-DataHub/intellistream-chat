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

package ai.intellistream.chat.security;

import io.micronaut.serde.annotation.Serdeable;

import java.io.Serializable;
import java.util.Objects;

/**
 * Lightweight immutable summary of an accessible customer workspace (Keycloak Organization).
 */
@Serdeable
public record TenantSummary(
        long tenantId,
        String slug,
        String keycloakOrgId,
        String name,
        boolean tenantAdmin
) implements Serializable {

    public TenantSummary {
        Objects.requireNonNull(slug, "slug");
        Objects.requireNonNull(keycloakOrgId, "keycloakOrgId");
        Objects.requireNonNull(name, "name");
    }
}
