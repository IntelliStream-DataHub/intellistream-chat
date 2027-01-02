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

import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.OidcSessionRefreshService;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.web.dto.ApiKeyDto;
import ai.intellistream.chat.web.dto.CreateApiKeyRequest;
import ai.intellistream.chat.web.dto.CreatedApiKeyDto;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Self-service management for personal API keys on {@code /profile}. Refuses requests
 * authenticated with an API key so a compromised key cannot mint or revoke keys.
 */
@Controller("/api/profile/api-keys")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class ApiKeyRestController {

    private final ApiKeyService apiKeyService;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final @Nullable OidcSessionRefreshService oidcSessionRefresh;

    @Inject
    public ApiKeyRestController(ApiKeyService apiKeyService,
                                CurrentUser currentUser,
                                RateLimiter rateLimiter,
                                @Nullable OidcSessionRefreshService oidcSessionRefresh) {
        this.apiKeyService = apiKeyService;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.oidcSessionRefresh = oidcSessionRefresh;
    }

    @Get
    public HttpResponse<List<ApiKeyDto>> list(Authentication auth, TenantContext tenant) {
        forbidApiKeyPrincipal(auth);
        var me = currentUser.resolve(auth, tenant);
        Instant now = Instant.now();
        var items = apiKeyService.listForUser(me.tenantId(), me.id()).stream()
                .map(k -> ApiKeyDto.from(k, now))
                .toList();
        return HttpResponse.ok(items).header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Post
    public HttpResponse<CreatedApiKeyDto> create(@Body @Valid CreateApiKeyRequest body,
                                                 Authentication auth,
                                                 TenantContext tenant) {
        forbidApiKeyPrincipal(auth);
        // Fast-fail before hitting DB/rate-limiter when a forced Keycloak revalidation is pending
        // (covers both browser OIDC sessions in transient backoff and pre-revocation Bearer JWTs
        // whose `iat` predates the revocation mark).
        Runnable revalidationGuard = () -> {
            if (oidcSessionRefresh != null && oidcSessionRefresh.isForcedRevalidationPending(auth)) {
                throw new AccessDeniedException(
                        "Your workspace membership is being re-verified. Please try again in a moment.");
            }
        };
        revalidationGuard.run();
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "api-key-create", 10, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Too many API key creations; try again in a minute.");
        }
        // Re-check inside ApiKeyService.create AFTER acquiring `users FOR UPDATE`, closing the
        // TOCTOU race with concurrent BanService.revokeCredentials (which sets the mark under the
        // same row lock before revoking existing keys).
        var created = apiKeyService.create(me.tenantId(), me.id(), body.name(), body.expiryDays(), revalidationGuard);
        var dto = new CreatedApiKeyDto(ApiKeyDto.from(created.key(), Instant.now()), created.rawToken());
        return HttpResponse.created(dto)
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Delete("/{id}")
    public HttpResponse<Void> revoke(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        forbidApiKeyPrincipal(auth);
        var me = currentUser.resolve(auth, tenant);
        apiKeyService.revoke(me.tenantId(), me.id(), id);
        return HttpResponse.<Void>noContent().header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    private static void forbidApiKeyPrincipal(Authentication auth) {
        if (auth instanceof ApiKeyAuthentication) {
            throw new AccessDeniedException("API keys cannot manage API keys.");
        }
    }
}
