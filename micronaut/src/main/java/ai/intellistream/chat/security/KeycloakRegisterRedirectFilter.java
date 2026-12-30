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

import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.ResponseFilter;
import io.micronaut.http.annotation.ServerFilter;

/**
 * Rewrites Keycloak's OIDC authorization redirect from {@code /protocol/openid-connect/auth} to
 * {@code /protocol/openid-connect/registrations} when the "Create account" button hits
 * {@code /oauth2/authorization/keycloak?action=register}, matching Spring's
 * {@code RegistrationAuthorizationRequestResolver}.
 */
@ServerFilter("/oauth2/authorization/keycloak")
public final class KeycloakRegisterRedirectFilter {

    private static final String AUTH_SUFFIX = "/protocol/openid-connect/auth";
    private static final String REGISTRATIONS_SUFFIX = "/protocol/openid-connect/registrations";

    @ResponseFilter
    public void rewriteToRegistrations(HttpRequest<?> request, MutableHttpResponse<?> response) {
        if (!"register".equals(request.getParameters().get("action"))) {
            return;
        }
        int status = response.getStatus().getCode();
        if (status < 300 || status >= 400) {
            return;
        }
        String location = response.getHeaders().get(HttpHeaders.LOCATION);
        if (location == null) {
            return;
        }
        int q = location.indexOf('?');
        String pathPart = q >= 0 ? location.substring(0, q) : location;
        String queryPart = q >= 0 ? location.substring(q) : "";
        if (pathPart.endsWith(AUTH_SUFFIX)) {
            String rewritten = pathPart.substring(0, pathPart.length() - AUTH_SUFFIX.length())
                    + REGISTRATIONS_SUFFIX + queryPart;
            response.getHeaders().set(HttpHeaders.LOCATION, rewritten);
        }
    }
}
