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

package ai.intellistream.chat.integration;

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.security.KeycloakOpenIdAuthenticationMapper;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.security.KeycloakRolesFinder;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.session.Session;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** Test-only endpoints used by integration tests to exercise CSRF, browser sessions, and HTML suspension pages. */
@Controller
class TestCsrfProbeController {

    @Get("/api/test-csrf/session-login")
    @Secured(SecurityRule.IS_ANONYMOUS)
    public ProbeResult sessionLogin(Session session,
                                    @QueryValue(defaultValue = "oidc-sub-browser") String sub,
                                    @QueryValue(defaultValue = "browseruser") String username,
                                    @QueryValue(defaultValue = "false") boolean admin,
                                    @Nullable @QueryValue String idToken) {
        var roles = List.of(KeycloakRolesFinder.ROLE_USER);
        var groups = admin
                ? List.of(KeycloakOrgClaimsParser.DEFAULT_ADMIN_GROUP)
                : List.of("/members");
        var defaultOrg = new KeycloakOrgMembership(
                Tenant.DEFAULT_KEYCLOAK_ORG_ID, Tenant.DEFAULT_SLUG, groups);
        var attrs = new java.util.HashMap<String, Object>();
        attrs.put("sub", sub);
        attrs.put("preferred_username", username);
        attrs.put("email", username + "@example.test");
        attrs.put("email_verified", Boolean.TRUE);
        attrs.put("name", username);
        attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_ORGANIZATIONS, List.of(defaultOrg));
        attrs.put(KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, Map.of(
                Tenant.DEFAULT_SLUG, Map.of(
                        "id", Tenant.DEFAULT_KEYCLOAK_ORG_ID,
                        "groups", groups)));
        if (idToken != null && !idToken.isBlank()) {
            attrs.put("openIdToken", idToken);
        }
        session.put(SecurityFilter.AUTHENTICATION, Authentication.build(username, roles, attrs));
        return new ProbeResult(true, username);
    }

    @Post("/api/test-csrf/open")
    @Secured(SecurityRule.IS_ANONYMOUS)
    public ProbeResult open(@Nullable Authentication auth) {
        return new ProbeResult(true, auth == null ? "anon" : auth.getName());
    }

    @Post(value = "/api/test-csrf/form", consumes = MediaType.APPLICATION_FORM_URLENCODED)
    @Secured(SecurityRule.IS_ANONYMOUS)
    public ProbeResult form(@Body Map<String, String> body, @Nullable Authentication auth) {
        return new ProbeResult(true, auth == null ? "anon" : auth.getName());
    }

    @Post("/api/test-csrf/authed")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public ProbeResult authed(Authentication auth) {
        return new ProbeResult(true, auth.getName());
    }

    @Get(value = "/test-page", produces = MediaType.TEXT_HTML)
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public String testPage() {
        return "<html><body>ok</body></html>";
    }

    @Serdeable
    public record ProbeResult(boolean ok, String who) {}
}
