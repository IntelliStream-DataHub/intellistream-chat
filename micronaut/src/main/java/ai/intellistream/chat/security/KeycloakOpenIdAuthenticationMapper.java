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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Maps Keycloak OIDC browser logins to Micronaut {@code Authentication} with:
 * <ul>
 *   <li>Workspace admin roles resolved via {@link KeycloakRolesFinder} from the verified ID token
 *       claims, plus the access token returned by the direct back-channel token exchange (extending
 *       Spring's ID-token-only {@code keycloakAuthoritiesMapper} so realms that omit
 *       {@code realm_access.roles} from the ID token still grant {@code ROLE_ADMIN}).</li>
 *   <li>Immutable {@code sub} claim always preserved in {@code attributes} (Micronaut's default
 *       mapper strips registered JWT claims, which would otherwise fail {@link CurrentUser#claimsOf}
 *       and {@code SuspensionEnforcementFilter}).</li>
 * </ul>
 */
@Singleton
@Replaces(DefaultOpenIdAuthenticationMapper.class)
public class KeycloakOpenIdAuthenticationMapper extends DefaultOpenIdAuthenticationMapper {

    private final KeycloakRolesFinder rolesFinder;

    public KeycloakOpenIdAuthenticationMapper(
            OpenIdAdditionalClaimsConfiguration additionalClaimsConfiguration,
            AuthenticationModeConfiguration authenticationModeConfiguration,
            @Nullable OpenIdConfiguration openIdConfiguration,
            Collection<OauthClientConfiguration> clientConfigurations,
            KeycloakRolesFinder rolesFinder) {
        super(additionalClaimsConfiguration, authenticationModeConfiguration, openIdConfiguration, clientConfigurations);
        this.rolesFinder = rolesFinder;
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
        // Keycloak places realm_access.roles in the access token returned by the direct
        // back-channel token exchange even when not mapped into the ID token.
        if (tokenResponse != null && tokenResponse.getAccessToken() != null) {
            try {
                var parsed = JWTParser.parse(tokenResponse.getAccessToken());
                var accessClaims = parsed.getJWTClaimsSet().getClaims();
                if (accessClaims != null) {
                    merged.addAll(rolesFinder.resolveRoles(accessClaims));
                }
            } catch (Exception ignored) {
                // Opaque or malformed access token: fall back to ID-token roles only.
            }
        }
        return new ArrayList<>(merged);
    }
}
