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
import java.util.Objects;

/**
 * Dedicated {@link Authentication} type produced ONLY by {@link BearerJwtAuthenticationFactory}
 * after Micronaut's full JWT signature, expiration, issuer, and {@link BearerJwtClientValidator}
 * pipeline has succeeded.
 *
 * <p>Allows {@link CsrfProtectionFilter} and {@link TenantResolutionFilter} to distinguish genuine
 * stateless Bearer JWT authentication from OIDC cookie sessions strictly by Java type, and exposes
 * pre-parsed Keycloak organization memberships from the verified JWT.
 */
public final class BearerJwtAuthentication implements Authentication {

    private final Authentication delegate;
    private final List<KeycloakOrgMembership> organizations;

    public BearerJwtAuthentication(Authentication delegate) {
        this(delegate, KeycloakOrgClaimsParser.parseClaims(
                Objects.requireNonNull(delegate, "delegate").getAttributes()));
    }

    public BearerJwtAuthentication(Authentication delegate, List<KeycloakOrgMembership> organizations) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.organizations = organizations == null ? List.of() : List.copyOf(organizations);
    }

    public List<KeycloakOrgMembership> getOrganizations() {
        return organizations;
    }

    @Override
    public Map<String, Object> getAttributes() {
        return delegate.getAttributes();
    }

    @Override
    public Collection<String> getRoles() {
        return delegate.getRoles();
    }

    @Override
    public String getName() {
        return delegate.getName();
    }
}
