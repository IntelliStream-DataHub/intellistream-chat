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

import io.micronaut.security.authentication.Authentication;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Dedicated {@link Authentication} type minted exclusively by {@link ApiKeyAuthenticationFetcher}.
 *
 * <p>Using a concrete Java type rather than string attributes prevents a misconfigured OIDC/JWT
 * claim mapper from forging internal API-key provenance or targeting another user's id.
 */
public final class ApiKeyAuthentication implements Authentication {

    private static final List<String> ROLES = List.of(KeycloakRolesFinder.ROLE_USER);

    private final long userId;
    private final String username;
    private final String subject;
    private final Map<String, Object> attributes;

    public ApiKeyAuthentication(long userId, String username, String subject) {
        this.userId = userId;
        this.username = username;
        this.subject = subject;
        this.attributes = Map.of(
                "sub", subject,
                "preferred_username", username
        );
    }

    public long getUserId() {
        return userId;
    }

    public String getSubject() {
        return subject;
    }

    @Override
    public String getName() {
        return username;
    }

    @Override
    public Collection<String> getRoles() {
        return ROLES;
    }

    @Override
    public Map<String, Object> getAttributes() {
        return attributes;
    }
}
