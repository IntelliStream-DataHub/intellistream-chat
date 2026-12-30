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
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MediaType;
import io.micronaut.http.server.exceptions.response.ErrorResponseProcessor;
import io.micronaut.security.authentication.AuthorizationException;
import io.micronaut.security.authentication.DefaultAuthorizationExceptionHandler;
import io.micronaut.security.authentication.WwwAuthenticateChallengeProvider;
import io.micronaut.security.config.RedirectConfiguration;
import io.micronaut.security.config.RedirectService;
import io.micronaut.security.errors.PriorToLoginPersistence;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Redirects unauthenticated browser HTML {@code GET} navigations (e.g. {@code /channels},
 * {@code /channels/{id}?m=...}, {@code /s/{id}/sign-in}) to Keycloak login while saving the target
 * URI via {@link PriorToLoginPersistence}, whereas {@code /api/**}, {@code /ws/**}, {@code /mcp/**},
 * non-GET requests, non-HTML clients, and {@code 403 Forbidden} responses stay HTTP status codes
 * and never overwrite the post-login landing target (matching Spring's {@code SecurityConfig}).
 */
@Singleton
@Replaces(DefaultAuthorizationExceptionHandler.class)
public class BrowserAuthorizationExceptionHandler extends DefaultAuthorizationExceptionHandler {

    public BrowserAuthorizationExceptionHandler(
            ErrorResponseProcessor<?> errorResponseProcessor,
            RedirectConfiguration redirectConfiguration,
            RedirectService redirectService,
            List<WwwAuthenticateChallengeProvider<HttpRequest<?>>> wwwAuthenticateChallengeProviders,
            @Nullable PriorToLoginPersistence<?, ?> priorToLoginPersistence) {
        super(errorResponseProcessor, redirectConfiguration, redirectService,
                wwwAuthenticateChallengeProviders, priorToLoginPersistence);
    }

    @Override
    protected boolean shouldRedirect(HttpRequest<?> request, AuthorizationException exception) {
        if (exception.isForbidden()) {
            return false;
        }
        if (request.getMethod() != HttpMethod.GET) {
            return false;
        }
        if (SameOriginPriorToLoginPersistence.sameOriginTarget(request.getUri()) == null) {
            return false;
        }
        return request.getHeaders().accept().stream()
                .anyMatch(mt -> MediaType.TEXT_HTML.equalsIgnoreCase(mt.getName()));
    }
}
