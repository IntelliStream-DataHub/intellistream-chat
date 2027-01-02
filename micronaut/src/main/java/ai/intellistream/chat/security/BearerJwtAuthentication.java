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
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Dedicated {@link Authentication} type produced ONLY by {@link BearerJwtAuthenticationFactory}
 * after the full Bearer JWT verification pipeline has succeeded:
 * <ol>
 *   <li>Micronaut JWKS cryptographic signature verification ({@code token.jwt.signatures.jwks.keycloak}),</li>
 *   <li>Micronaut {@code exp} / {@code nbf} temporal claim validators, and</li>
 *   <li>{@link BearerJwtClientValidator} verifying exact {@code iss} match against
 *       {@code ichat.security.keycloak.issuer-uri}, non-blank {@code sub}, allowed {@code typ}
 *       (absent or {@code "Bearer"}, rejecting {@code "ID"}/{@code "Refresh"}/{@code "Offline"}),
 *       and accepted {@code azp}/{@code aud} client id.</li>
 * </ol>
 *
 * <p>Allows {@link CsrfProtectionFilter}, {@link TenantResolutionFilter}, and {@code WsEndpoint}
 * to distinguish genuine stateless Bearer JWT authentication from OIDC cookie sessions strictly by
 * Java type, exposes pre-parsed Keycloak organization memberships, and surfaces {@link #getExpiresAt()}
 * so long-lived WebSocket connections are terminated when the underlying JWT expires.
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

    /**
     * Returns the JWT's {@code exp} expiration instant if present in the verified claims, supporting
     * {@link Date} (Nimbus default), {@link Instant}, and RFC 7519 numeric epoch seconds.
     */
    public @Nullable Instant getExpiresAt() {
        return claimInstant(delegate.getAttributes().get("exp"));
    }

    /**
     * Returns the JWT's {@code iat} issued-at instant if present in the verified claims, supporting
     * {@link Date} (Nimbus default), {@link Instant}, and RFC 7519 numeric epoch seconds.
     */
    public @Nullable Instant getIssuedAt() {
        return claimInstant(delegate.getAttributes().get("iat"));
    }

    private static @Nullable Instant claimInstant(@Nullable Object raw) {
        if (raw instanceof Date d) {
            return d.toInstant();
        }
        if (raw instanceof Instant i) {
            return i;
        }
        if (raw instanceof Number n) {
            return Instant.ofEpochSecond(n.longValue());
        }
        return null;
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
