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

package ai.intellistream.chat.web;

import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.rules.SecurityRule;

import java.net.URI;

/**
 * Redirects {@code GET /login} (Keycloak client Home URL / post-verification target) straight to
 * Micronaut OAuth2's Keycloak authorization endpoint ({@code /oauth2/authorization/keycloak},
 * matching Spring Security's path so existing Keycloak redirect URIs need zero changes).
 */
@Controller
public class LoginRedirectController {

    private static final URI KEYCLOAK_LOGIN = URI.create("/oauth2/authorization/keycloak");

    @Get("/login")
    @Secured(SecurityRule.IS_ANONYMOUS)
    public HttpResponse<?> login() {
        return HttpResponse.seeOther(KEYCLOAK_LOGIN);
    }
}
