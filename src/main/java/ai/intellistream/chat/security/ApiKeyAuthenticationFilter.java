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

import ai.intellistream.chat.secretshare.ClientAddress;
import ai.intellistream.chat.service.ApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Authenticates requests carrying an {@code Authorization: Bearer ichat_...} personal API key
 * (and rejects unauthenticated {@code /mcp} requests with a JSON 401 instead of an HTML redirect).
 *
 * <p>Disabled from servlet auto-registration via {@code FilterRegistrationBean} in
 * {@code SecurityConfig} (same pattern as {@code SuspensionEnforcementFilter}) so it runs solely
 * inside {@code apiKeyFilterChain}, registered before {@code AnonymousAuthenticationFilter} so
 * {@code ExceptionTranslationFilter} and its {@code AccessDeniedHandler} observe the populated
 * {@code SecurityContext} (and {@code SecurityContextHolderFilter} clears it after the response).
 */
@Component
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    public static final int MAX_INVALID_PER_MINUTE = 30;
    private static final String INVALID_KEY_BUCKET = "api-key-invalid";

    private static final String MISSING_BODY =
            "{\"code\":\"unauthorized\",\"message\":\"Authentication required. Provide Authorization: Bearer ichat_...\",\"error\":\"Authentication required\"}";
    private static final String INVALID_BODY =
            "{\"code\":\"unauthorized\",\"message\":\"Invalid, expired, or revoked API key.\",\"error\":\"Invalid, expired, or revoked API key.\"}";
    private static final String RATE_LIMITED_BODY =
            "{\"code\":\"rate_limited\",\"message\":\"Too many invalid API key attempts — slow down.\",\"error\":\"Too many invalid API key attempts — slow down.\"}";

    private final ApiKeyService apiKeyService;
    private final RateLimiter rateLimiter;

    @Autowired
    public ApiKeyAuthenticationFilter(ApiKeyService apiKeyService, RateLimiter rateLimiter) {
        this.apiKeyService = apiKeyService;
        this.rateLimiter = rateLimiter;
    }

    public ApiKeyAuthenticationFilter(ApiKeyService apiKeyService) {
        this(apiKeyService, new RateLimiter());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        var token = extractBearer(request);
        if (token == null || token.isEmpty()) {
            unauthorized(response, "Bearer realm=\"intellistream-chat\"", MISSING_BODY);
            return;
        }
        var clientIp = ClientAddress.literalOrNull(request.getRemoteAddr());
        if (clientIp == null) {
            clientIp = "unknown";
        }
        if (rateLimiter != null && rateLimiter.isOverLimit(
                clientIp, INVALID_KEY_BUCKET, MAX_INVALID_PER_MINUTE, Duration.ofMinutes(1))) {
            tooManyRequests(response);
            return;
        }
        // Reject disabled feature or structurally malformed tokens BEFORE entering @Transactional
        // ApiKeyService.authenticate so invalid-token floods cannot check out primary DB connections.
        var authenticated = (apiKeyService.isEnabled() && ApiKeyService.looksLikeApiKey(token))
                ? apiKeyService.authenticate(token)
                : java.util.Optional.<ApiKeyService.AuthenticatedKey>empty();
        if (authenticated.isEmpty()) {
            if (rateLimiter != null && !rateLimiter.tryAcquire(
                    clientIp, INVALID_KEY_BUCKET, MAX_INVALID_PER_MINUTE, Duration.ofMinutes(1))) {
                tooManyRequests(response);
                return;
            }
            unauthorized(response, "Bearer realm=\"intellistream-chat\", error=\"invalid_token\"", INVALID_BODY);
            return;
        }
        var auth = authenticated.get();
        var user = auth.user();
        var springAuth = new ApiKeyAuthenticationToken(
                user.getId(), user.getSubject(), user.getUsername(), auth.keyId());
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(springAuth);
        SecurityContextHolder.setContext(context);
        // Do NOT clear SecurityContextHolder here: SecurityContextHolderFilter clears it after
        // ExceptionTranslationFilter / AccessDeniedHandler finish handling any downstream 403.
        chain.doFilter(request, response);
    }

    public static String extractBearer(HttpServletRequest request) {
        var header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        return header.substring(7).trim();
    }

    private static void unauthorized(HttpServletResponse response, String wwwAuth, String body) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("WWW-Authenticate", wwwAuth);
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write(body);
    }

    private static void tooManyRequests(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Retry-After", "60");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write(RATE_LIMITED_BODY);
    }
}
