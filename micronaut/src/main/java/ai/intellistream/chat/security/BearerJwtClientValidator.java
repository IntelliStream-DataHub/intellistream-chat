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

import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import io.micronaut.security.token.Claims;
import io.micronaut.security.token.jwt.validator.GenericJwtClaimsValidator;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Enforces the application's JWT claims contract on top of Micronaut's JWKS signature and
 * {@code exp}/{@code nbf} validators.
 *
 * <p>Because Micronaut Security invokes every {@link GenericJwtClaimsValidator} on BOTH Bearer
 * API/WS JWTs ({@code NimbusReactiveJsonWebTokenValidator}) AND OIDC login-callback ID tokens
 * ({@code DefaultReactiveOpenIdTokenResponseValidator}), this validator checks invariants shared
 * by both token kinds while strictly rejecting non-Bearer tokens on the Bearer path:
 * <ul>
 *   <li>{@code iss}: exact match against {@code ichat.security.keycloak.issuer-uri} (trailing-slash
 *       normalized), preventing cross-issuer token acceptance if JWKS keys are shared/reused.</li>
 *   <li>{@code sub}: non-blank subject claim required.</li>
 *   <li>{@code typ}: always rejects refresh/offline tokens ({@code "Refresh"}, {@code "Offline"}),
 *       unknown/blank types, and non-string values; allows {@code "ID"} ONLY on non-Bearer OIDC
 *       login callbacks ({@code request == null || !hasBearerAuthorization(request)}), while
 *       rejecting {@code "ID"} on Bearer requests (also enforced unconditionally in
 *       {@link BearerJwtAuthenticationFactory}).</li>
 *   <li>{@code azp}/{@code aud}: must match at least one client id in
 *       {@code ichat.security.jwt.accepted-clients} (falling back to
 *       {@code ichat.security.keycloak.client-id}).</li>
 * </ul>
 */
@Singleton
public class BearerJwtClientValidator implements GenericJwtClaimsValidator<HttpRequest<?>> {

    static final String DEFAULT_ISSUER_URI = "http://localhost:8081/realms/ichat-realm";

    private final Set<String> acceptedClients;
    private final String expectedIssuer;

    public BearerJwtClientValidator(String acceptedClientsCsv) {
        this(acceptedClientsCsv, null, DEFAULT_ISSUER_URI);
    }

    public BearerJwtClientValidator(@Nullable String acceptedClientsCsv,
                                    @Nullable String defaultClientId) {
        this(acceptedClientsCsv, defaultClientId, DEFAULT_ISSUER_URI);
    }

    @Inject
    public BearerJwtClientValidator(
            @Value("${ichat.security.jwt.accepted-clients:}") @Nullable String acceptedClientsCsv,
            @Value("${ichat.security.keycloak.client-id:ichat-client}") @Nullable String defaultClientId,
            @Value("${ichat.security.keycloak.issuer-uri:}") @Nullable String expectedIssuerUri) {
        String effective = (acceptedClientsCsv != null && !acceptedClientsCsv.isBlank())
                ? acceptedClientsCsv
                : defaultClientId;
        this.acceptedClients = effective == null ? Set.of() : Arrays.stream(effective.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        if (this.acceptedClients.isEmpty()) {
            throw new IllegalStateException("ichat.security.jwt.accepted-clients must list at least one client id");
        }
        String normalizedIssuer = normalizeIssuer(expectedIssuerUri);
        if (normalizedIssuer == null) {
            throw new IllegalStateException("ichat.security.keycloak.issuer-uri must not be blank");
        }
        this.expectedIssuer = normalizedIssuer;
    }

    @Override
    public boolean validate(Claims claims, @Nullable HttpRequest<?> request) {
        if (claims == null) {
            return false;
        }
        boolean bearerRequest = request != null && CsrfProtectionFilter.hasBearerAuthorization(request);
        return matchesExpectedIssuer(claims)
                && hasNonBlankSubject(claims)
                && hasAllowedTokenType(claims, bearerRequest)
                && matchesAcceptedClient(claims);
    }

    private boolean matchesExpectedIssuer(Claims claims) {
        Object iss = claims.get("iss");
        if (!(iss instanceof String s)) {
            return false;
        }
        return expectedIssuer.equals(normalizeIssuer(s));
    }

    private static boolean hasNonBlankSubject(Claims claims) {
        Object sub = claims.get("sub");
        return sub instanceof String s && !s.isBlank();
    }

    private static boolean hasAllowedTokenType(Claims claims, boolean bearerRequest) {
        Object typ = claims.get("typ");
        if (bearerRequest) {
            return isAllowedBearerTokenType(typ);
        }
        if (typ == null) {
            return true;
        }
        if (!(typ instanceof String s)) {
            return false;
        }
        String trimmed = s.trim();
        // OIDC login callbacks pass ID tokens (typ="ID") through GenericJwtClaimsValidator with
        // no Bearer header; refresh/offline tokens are never valid on either path.
        return "Bearer".equalsIgnoreCase(trimmed) || "ID".equalsIgnoreCase(trimmed);
    }

    /**
     * Strict Bearer access-token {@code typ} check used both here (for Bearer requests) and
     * unconditionally in {@link BearerJwtAuthenticationFactory} so ID/Refresh/Offline tokens can
     * never produce a {@link BearerJwtAuthentication}.
     */
    public static boolean isAllowedBearerTokenType(@Nullable Object typ) {
        if (typ == null) {
            // Standard OAuth2 JWTs without a Keycloak `typ` payload claim remain allowed;
            // when `typ` IS present, only Bearer access tokens are permitted.
            return true;
        }
        return typ instanceof String s && "Bearer".equalsIgnoreCase(s.trim());
    }

    private boolean matchesAcceptedClient(Claims claims) {
        Object azp = claims.get("azp");
        if (azp instanceof String s && acceptedClients.contains(s)) {
            return true;
        }
        Object aud = claims.get("aud");
        if (aud instanceof String s && acceptedClients.contains(s)) {
            return true;
        }
        if (aud instanceof Collection<?> audList) {
            for (Object entry : audList) {
                if (entry instanceof String s && acceptedClients.contains(s)) {
                    return true;
                }
            }
        }
        return false;
    }

    static @Nullable String normalizeIssuer(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().replaceAll("/+$", "");
        return trimmed.isEmpty() ? null : trimmed;
    }
}
