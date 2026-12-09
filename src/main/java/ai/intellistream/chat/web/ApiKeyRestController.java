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

import ai.intellistream.chat.security.ApiKeyAuthenticationToken;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.web.dto.ApiKeyDto;
import ai.intellistream.chat.web.dto.CreateApiKeyRequest;
import ai.intellistream.chat.web.dto.CreatedApiKeyDto;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Self-service management for personal API keys on {@code /profile}.
 *
 * <p>Requests authenticated with an API key are refused both at the security filter chain
 * ({@code SecurityConfig.apiKeyFilterChain}) and here so a compromised key can never mint fresh
 * keys or revoke the owner's existing keys.
 */
@RestController
@RequestMapping("/api/profile/api-keys")
public class ApiKeyRestController {

    private final ApiKeyService apiKeyService;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public ApiKeyRestController(ApiKeyService apiKeyService,
                                CurrentUser currentUser,
                                RateLimiter rateLimiter) {
        this.apiKeyService = apiKeyService;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping
    public ResponseEntity<List<ApiKeyDto>> list(Principal principal) {
        forbidApiKeyPrincipal(principal);
        var me = currentUser.resolve(principal);
        var now = Instant.now();
        var items = apiKeyService.listForUser(me).stream()
                .map(k -> ApiKeyDto.from(k, now))
                .toList();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(items);
    }

    @PostMapping
    public ResponseEntity<CreatedApiKeyDto> create(@Valid @RequestBody CreateApiKeyRequest body,
                                                   Principal principal) {
        forbidApiKeyPrincipal(principal);
        var me = currentUser.resolve(principal);
        if (!rateLimiter.tryAcquire(me.getUsername(), "api-key-create", 10, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("Too many API key creations; try again in a minute.");
        }
        var created = apiKeyService.create(me, body.name(), body.expiryDays());
        var dto = new CreatedApiKeyDto(ApiKeyDto.from(created.apiKey(), Instant.now()), created.plaintextToken());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(dto);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@PathVariable Long id, Principal principal) {
        forbidApiKeyPrincipal(principal);
        var me = currentUser.resolve(principal);
        apiKeyService.revoke(me, id);
        return ResponseEntity.noContent()
                .cacheControl(CacheControl.noStore())
                .build();
    }

    private static void forbidApiKeyPrincipal(Principal principal) {
        if (principal instanceof ApiKeyAuthenticationToken) {
            throw new AccessDeniedException("API keys cannot manage API keys.");
        }
    }
}
