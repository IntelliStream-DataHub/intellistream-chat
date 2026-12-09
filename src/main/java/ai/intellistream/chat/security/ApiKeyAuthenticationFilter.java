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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationFilter.class);

    /** Per (client IP + key prefix) failure cap: stops one looping expired key without affecting other keys on the same NAT IP. */
    public static final int MAX_INVALID_PER_MINUTE = 30;
    /** Per client IP failure cap across distinct well-formed prefixes: bounds random-key sprays from one host. */
    public static final int MAX_INVALID_PER_IP_PER_MINUTE = 120;

    private static final String INVALID_PREFIX_BUCKET = "api-key-invalid-prefix";
    private static final String INVALID_IP_BUCKET = "api-key-invalid-ip";
    private static final int PREFIX_BUCKET_LEN = 12;

    private static final String MISSING_BODY =
            "{\"code\":\"unauthorized\",\"message\":\"Authentication required. Provide Authorization: Bearer ichat_...\",\"error\":\"Authentication required\"}";
    private static final String INVALID_BODY =
            "{\"code\":\"unauthorized\",\"message\":\"Invalid, expired, or revoked API key.\",\"error\":\"Invalid, expired, or revoked API key.\"}";
    private static final String SUSPENDED_MESSAGE =
            "Your account has been suspended. Contact an administrator if you think this is a mistake.";
    private static final String SUSPENDED_BODY =
            "{\"code\":\"account_suspended\",\"message\":\"" + SUSPENDED_MESSAGE + "\",\"error\":\"" + SUSPENDED_MESSAGE + "\"}";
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
        boolean wellFormed = ApiKeyService.looksLikeApiKey(token);
        boolean dbEligible = apiKeyService.isEnabled() && wellFormed;
        // Key on dbEligible (not wellFormed) so when api-keys.enabled=false an attacker spraying
        // distinct well-formed prefixes collapses into one per-IP ":disabled" bucket instead of
        // allocating unbounded RateLimiter entries.
        var prefixKey = clientIp + ":" + (dbEligible
                ? token.substring(0, Math.min(PREFIX_BUCKET_LEN, token.length()))
                : (wellFormed ? "disabled" : "malformed"));

        // Check per-(IP + key prefix) FIRST so a single broken agent looping on an expired 1-day
        // key hits 429 on its own prefix bucket without tripping the shared per-IP bucket for
        // other valid keys behind the same office NAT, CI runner, or VPN exit IP.
        // Never use a global pre-auth lockout bucket (which would allow an unauthenticated flood
        // to DoS all valid API keys server-wide). Malformed/disabled tokens never touch the DB
        // and only count against their own malformed prefix bucket.
        var window = Duration.ofMinutes(1);
        if (rateLimiter != null && (
                rateLimiter.isOverLimit(prefixKey, INVALID_PREFIX_BUCKET, MAX_INVALID_PER_MINUTE, window)
                        || (dbEligible && rateLimiter.isOverLimit(clientIp, INVALID_IP_BUCKET, MAX_INVALID_PER_IP_PER_MINUTE, window)))) {
            tooManyRequests(response);
            return;
        }
        // Reject disabled feature or structurally malformed tokens BEFORE entering @Transactional
        // ApiKeyService.verify so invalid-token floods cannot check out primary DB connections.
        var result = dbEligible
                ? apiKeyService.verify(token)
                : ApiKeyService.VerifyResult.INVALID;
        if (result instanceof ApiKeyService.VerifyResult.Suspended suspended) {
            log.info("Refused API key request from suspended account {} to {}",
                    suspended.user().getUsername(), request.getRequestURI());
            forbiddenSuspended(response);
            return;
        }
        if (!(result instanceof ApiKeyService.VerifyResult.Valid valid)) {
            if (rateLimiter != null) {
                // Short-circuit: if the narrower prefix bucket is already exhausted under
                // concurrency, do NOT spill into the wider per-IP bucket. And never charge
                // zero-DB-cost malformed/disabled rejections against the shared per-IP bucket.
                boolean blocked = !rateLimiter.tryAcquire(prefixKey, INVALID_PREFIX_BUCKET, MAX_INVALID_PER_MINUTE, window)
                        || (dbEligible && !rateLimiter.tryAcquire(clientIp, INVALID_IP_BUCKET, MAX_INVALID_PER_IP_PER_MINUTE, window));
                if (blocked) {
                    tooManyRequests(response);
                    return;
                }
            }
            unauthorized(response, "Bearer realm=\"intellistream-chat\", error=\"invalid_token\"", INVALID_BODY);
            return;
        }
        var auth = valid.key();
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

    private static void forbiddenSuspended(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write(SUSPENDED_BODY);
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
