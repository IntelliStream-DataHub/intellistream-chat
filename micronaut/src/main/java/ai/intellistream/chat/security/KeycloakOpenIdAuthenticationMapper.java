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

import com.nimbusds.jwt.JWTParser;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.config.AuthenticationModeConfiguration;
import io.micronaut.security.oauth2.configuration.OauthClientConfiguration;
import io.micronaut.security.oauth2.configuration.OpenIdAdditionalClaimsConfiguration;
import io.micronaut.security.oauth2.configuration.OpenIdConfiguration;
import io.micronaut.security.oauth2.endpoint.token.response.DefaultOpenIdAuthenticationMapper;
import io.micronaut.security.oauth2.endpoint.token.response.OpenIdClaims;
import io.micronaut.security.oauth2.endpoint.token.response.OpenIdTokenResponse;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Maps Keycloak OIDC browser logins to Micronaut {@link Authentication} with:
 * <ul>
 *   <li>Realm roles resolved via {@link KeycloakRolesFinder} (never granting global tenant admin).</li>
 *   <li>Normalized Keycloak Organization &amp; Organization Group memberships parsed once via
 *       {@link KeycloakOrgClaimsParser} (ID token first, falling back to the back-channel access
 *       token if absent) and stored in {@link #ATTR_ORGANIZATIONS}.</li>
 *   <li>Server-side OIDC refresh token and timestamps preserved in session-backed
 *       {@code Authentication} attributes for {@link OidcSessionRefreshService}.</li>
 *   <li>Immutable {@code sub} claim always preserved in {@code attributes}.</li>
 * </ul>
 */
@Singleton
@Replaces(DefaultOpenIdAuthenticationMapper.class)
public class KeycloakOpenIdAuthenticationMapper extends DefaultOpenIdAuthenticationMapper {

    /** Parsed {@code List<KeycloakOrgMembership>} stored in session-backed {@link Authentication} attributes. */
    public static final String ATTR_ORGANIZATIONS = "ichat.orgs";
    /** Server-side OIDC refresh token (never sent to browsers or cookies). */
    public static final String ATTR_REFRESH_TOKEN = "ichat.oidc.refreshToken";
    /** Epoch millis of the last OIDC organization claim load/refresh. */
    public static final String ATTR_LAST_ORG_REFRESH_AT = "ichat.oidc.lastOrgRefreshAt";
    /** Epoch millis when the access token expires (informational). */
    public static final String ATTR_ACCESS_EXPIRES_AT = "ichat.oidc.accessExpiresAt";

    private final KeycloakRolesFinder rolesFinder;
    private final KeycloakOrgClaimsParser orgClaimsParser;

    public KeycloakOpenIdAuthenticationMapper(
            OpenIdAdditionalClaimsConfiguration additionalClaimsConfiguration,
            AuthenticationModeConfiguration authenticationModeConfiguration,
            @Nullable OpenIdConfiguration openIdConfiguration,
            Collection<OauthClientConfiguration> clientConfigurations,
            KeycloakRolesFinder rolesFinder,
            KeycloakOrgClaimsParser orgClaimsParser) {
        super(additionalClaimsConfiguration, authenticationModeConfiguration, openIdConfiguration, clientConfigurations);
        this.rolesFinder = rolesFinder;
        this.orgClaimsParser = orgClaimsParser;
    }

    @Override
    protected Map<String, Object> buildAttributes(String providerName,
                                                  OpenIdTokenResponse tokenResponse,
                                                  OpenIdClaims openIdClaims) {
        Map<String, Object> attrs = super.buildAttributes(providerName, tokenResponse, openIdClaims);
        if (openIdClaims != null && openIdClaims.getSubject() != null && !openIdClaims.getSubject().isBlank()) {
            attrs.put("sub", openIdClaims.getSubject());
        }
        if (tokenResponse != null && tokenResponse.getIdToken() != null && !tokenResponse.getIdToken().isBlank()) {
            attrs.put("openIdToken", tokenResponse.getIdToken());
        }

        Map<String, Object> accessClaims = parseAccessTokenClaims(tokenResponse);
        List<KeycloakOrgMembership> orgs = openIdClaims != null && openIdClaims.getClaims() != null
                ? orgClaimsParser.parse(openIdClaims.getClaims())
                : List.of();
        if (orgs.isEmpty() && accessClaims != null) {
            orgs = orgClaimsParser.parse(accessClaims);
        }
        attrs.put(ATTR_ORGANIZATIONS, orgs);

        long now = System.currentTimeMillis();
        attrs.put(ATTR_LAST_ORG_REFRESH_AT, now);
        if (tokenResponse != null) {
            String refreshToken = tokenResponse.getRefreshToken();
            if (refreshToken != null && !refreshToken.isBlank()) {
                attrs.put(ATTR_REFRESH_TOKEN, refreshToken);
            }
            Long accessExpiresAt = resolveAccessExpiresAt(tokenResponse, accessClaims, now);
            if (accessExpiresAt != null) {
                attrs.put(ATTR_ACCESS_EXPIRES_AT, accessExpiresAt);
            }
        }
        return attrs;
    }

    @Override
    protected List<String> getRoles(String providerName,
                                    OpenIdTokenResponse tokenResponse,
                                    OpenIdClaims openIdClaims) {
        var merged = new LinkedHashSet<String>();
        merged.add(KeycloakRolesFinder.ROLE_USER);
        if (openIdClaims != null && openIdClaims.getClaims() != null) {
            merged.addAll(rolesFinder.resolveRoles(openIdClaims.getClaims()));
        }
        Map<String, Object> accessClaims = parseAccessTokenClaims(tokenResponse);
        if (accessClaims != null) {
            merged.addAll(rolesFinder.resolveRoles(accessClaims));
        }
        return new ArrayList<>(merged);
    }

    /**
     * Extracts normalized Keycloak organization memberships from any {@link Authentication}:
     * <ul>
     *   <li>{@link ApiKeyAuthentication}: always empty (API keys are bound to one tenant via
     *       {@code tenantId}, not OIDC org claims).</li>
     *   <li>{@link BearerJwtAuthentication}: pre-parsed {@link BearerJwtAuthentication#getOrganizations()}.</li>
     *   <li>OIDC session {@link Authentication}: pre-parsed {@link #ATTR_ORGANIZATIONS} list, with
     *       fallback to {@link KeycloakOrgClaimsParser#parse(Map)} for synthetic/test principals.</li>
     * </ul>
     */
    public static List<KeycloakOrgMembership> organizationsOf(@Nullable Authentication auth,
                                                              KeycloakOrgClaimsParser parser) {
        if (auth == null || auth instanceof ApiKeyAuthentication) {
            return List.of();
        }
        if (auth instanceof BearerJwtAuthentication bearer) {
            return bearer.getOrganizations();
        }
        var attrs = auth.getAttributes();
        if (attrs == null || attrs.isEmpty()) {
            return List.of();
        }
        Object stored = attrs.get(ATTR_ORGANIZATIONS);
        if (stored instanceof List<?> list) {
            if (list.isEmpty()) {
                return List.of();
            }
            var typed = new ArrayList<KeycloakOrgMembership>(list.size());
            boolean allTyped = true;
            for (Object item : list) {
                if (item instanceof KeycloakOrgMembership m) {
                    typed.add(m);
                } else {
                    allTyped = false;
                    break;
                }
            }
            if (allTyped) {
                return List.copyOf(typed);
            }
        }
        return parser.parse(attrs);
    }

    private static @Nullable Map<String, Object> parseAccessTokenClaims(@Nullable OpenIdTokenResponse tokenResponse) {
        if (tokenResponse == null || tokenResponse.getAccessToken() == null || tokenResponse.getAccessToken().isBlank()) {
            return null;
        }
        try {
            return JWTParser.parse(tokenResponse.getAccessToken()).getJWTClaimsSet().getClaims();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static @Nullable Long resolveAccessExpiresAt(OpenIdTokenResponse tokenResponse,
                                                         @Nullable Map<String, Object> accessClaims,
                                                         long nowMillis) {
        Integer expiresIn = tokenResponse.getExpiresIn();
        if (expiresIn != null && expiresIn > 0) {
            return nowMillis + expiresIn * 1000L;
        }
        if (accessClaims != null) {
            Object exp = accessClaims.get("exp");
            if (exp instanceof Date d) {
                return d.getTime();
            }
            if (exp instanceof Number n) {
                return n.longValue() * 1000L;
            }
        }
        return null;
    }
}
