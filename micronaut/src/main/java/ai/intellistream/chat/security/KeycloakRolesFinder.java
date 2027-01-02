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

import io.micronaut.context.annotation.Replaces;
import io.micronaut.security.token.DefaultRolesFinder;
import io.micronaut.security.token.RolesFinder;
import jakarta.inject.Singleton;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Extracts IntelliStream Chat roles from Keycloak's {@code realm_access.roles} claim.
 *
 * <p>Maps {@code ichat-admin} → {@code ROLE_ADMIN} and grants {@code ROLE_USER} to authenticated
 * workspace users (matching Spring's {@code KeycloakRolesConverter}). A bare Keycloak {@code admin}
 * role is deliberately ignored.
 */
@Singleton
@Replaces(DefaultRolesFinder.class)
public class KeycloakRolesFinder implements RolesFinder {

    public static final String ROLE_ADMIN = "ROLE_ADMIN";
    public static final String ROLE_USER = "ROLE_USER";

    @Override
    public List<String> resolveRoles(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return List.of();
        }
        var roles = new ArrayList<String>(2);
        roles.add(ROLE_USER);
        Object realmAccessObj = attributes.get("realm_access");
        if (realmAccessObj instanceof Map<?, ?> realmAccess) {
            Object rolesObj = realmAccess.get("roles");
            if (rolesObj instanceof Collection<?> rawRoles && rawRoles.contains("ichat-admin")) {
                roles.add(ROLE_ADMIN);
            }
        }
        return List.copyOf(roles);
    }
}
