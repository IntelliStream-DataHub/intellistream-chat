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
import org.jspecify.annotations.Nullable;

import java.io.Serializable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Normalized membership of an authenticated user in one Keycloak Organization, extracted from the
 * OIDC/JWT {@code organization} claim emitted by Keycloak 26's
 * {@code oidc-organization-membership-mapper} and {@code oidc-organization-group-membership-mapper}.
 */
@Serdeable
public record KeycloakOrgMembership(
        String keycloakOrgId,
        String alias,
        List<String> groups
) implements Serializable {

    public KeycloakOrgMembership {
        Objects.requireNonNull(keycloakOrgId, "keycloakOrgId");
        Objects.requireNonNull(alias, "alias");
        if (groups == null || groups.isEmpty()) {
            groups = List.of();
        } else {
            var normalized = new LinkedHashSet<String>(groups.size());
            for (String g : groups) {
                String path = KeycloakOrgClaimsParser.normalizeGroupPath(g);
                if (path != null) {
                    normalized.add(path);
                }
            }
            groups = List.copyOf(normalized);
        }
    }

    /**
     * Returns {@code true} iff this organization's group list includes the configured admin group
     * path (normalized with a leading {@code /}, e.g. {@code /workspace-admins}).
     */
    public boolean isAdmin(@Nullable String adminGroupPath) {
        String normalized = KeycloakOrgClaimsParser.normalizeGroupPath(adminGroupPath);
        return normalized != null && groups.contains(normalized);
    }
}
