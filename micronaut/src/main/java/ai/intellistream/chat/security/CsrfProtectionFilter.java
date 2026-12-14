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

import ai.intellistream.chat.config.SecurityHeadersFilter;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ResponseFilter;
import io.micronaut.http.annotation.ServerFilter;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.http.cookie.SameSite;
import io.micronaut.http.filter.ServerFilterPhase;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

/**
 * Double-submit cookie CSRF protection + Bearer-vs-Session isolation (matching Spring's two
 * filter chains):
 * <ul>
 *   <li>Runs after {@link SecurityFilter} so it inspects the resolved {@link Authentication},
 *       never just a raw {@code Authorization: Bearer} header.</li>
 *   <li>Refuses requests carrying {@code Authorization: Bearer ...} that fell back to a cookie
 *       session (e.g. a bogus/revoked Bearer header + session cookie), preventing CSRF bypass via
 *       dummy Bearer headers.</li>
 *   <li>Exempts CSRF only when authenticated via stateless Bearer ({@link ApiKeyAuthentication} or
 *       a validated Bearer JWT with no session cookie fallback).</li>
 *   <li>Skips setting {@code XSRF-TOKEN} on cacheable static assets and {@code /actuator/health}
 *       so shared caches never see {@code Set-Cookie} alongside {@code immutable}.</li>
 * </ul>
 */
@ServerFilter("/**")
public final class CsrfProtectionFilter implements Ordered {

    public static final String COOKIE_NAME = "XSRF-TOKEN";
    public static final String HEADER_NAME = "X-XSRF-TOKEN";

    private static final Set<HttpMethod> SAFE_METHODS = Set.of(
            HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE);
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    @Override
    public int getOrder() {
        // Explicit order after SuspensionEnforcementFilter (SECURITY.after()) so suspended users
        // deterministically receive 403 Account suspended before CSRF validation.
        return ServerFilterPhase.SECURITY.after() + 10;
    }

    @RequestFilter
    public @Nullable HttpResponse<?> enforceCsrf(HttpRequest<?> request) {
        var auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        boolean bearerHeader = hasBearerAuthorization(request);
        boolean statelessBearerAuth = isStatelessBearerAuthentication(auth, bearerHeader);

        // Mirror Spring's stateless Bearer chain: a request carrying Authorization: Bearer must
        // NEVER silently fall back to authenticating via a session cookie.
        if (bearerHeader && auth != null && !statelessBearerAuth) {
            return HttpResponse.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Invalid bearer credential"));
        }

        if (SAFE_METHODS.contains(request.getMethod())) {
            return null;
        }
        if (statelessBearerAuth) {
            return null;
        }

        String cookieToken = request.getCookies().findCookie(COOKIE_NAME)
                .map(Cookie::getValue)
                .orElse(null);
        String headerToken = request.getHeaders().get(HEADER_NAME);
        if (cookieToken == null || cookieToken.isBlank() || headerToken == null || headerToken.isBlank()) {
            return HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token"));
        }
        if (!MessageDigest.isEqual(
                cookieToken.getBytes(StandardCharsets.UTF_8),
                headerToken.getBytes(StandardCharsets.UTF_8))) {
            return HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Invalid CSRF token"));
        }
        return null;
    }

    @ResponseFilter
    public void ensureCsrfCookie(HttpRequest<?> request, MutableHttpResponse<?> response) {
        if (!SAFE_METHODS.contains(request.getMethod()) || hasBearerAuthorization(request)) {
            return;
        }
        if (isNonCsrfPath(request.getPath())) {
            return;
        }
        if (request.getCookies().findCookie(COOKIE_NAME).isPresent()) {
            return;
        }
        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        String token = B64_URL.encodeToString(bytes);
        Cookie cookie = Cookie.of(COOKIE_NAME, token)
                .path("/")
                .httpOnly(false)
                .sameSite(SameSite.Strict)
                .secure(SecurityHeadersFilter.isEffectivelyHttps(request));
        response.cookie(cookie);
    }

    private static boolean isStatelessBearerAuthentication(@Nullable Authentication auth,
                                                           boolean bearerHeader) {
        if (!bearerHeader || auth == null) {
            return false;
        }
        return auth instanceof ApiKeyAuthentication || auth instanceof BearerJwtAuthentication;
    }

    private static boolean isNonCsrfPath(String path) {
        if (path == null) return false;
        return path.equals("/actuator/health")
                || path.startsWith("/js/")
                || path.startsWith("/css/")
                || path.startsWith("/img/")
                || path.startsWith("/fonts/");
    }

    static boolean hasBearerAuthorization(HttpRequest<?> request) {
        String auth = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
        return auth != null && auth.length() > 7 && auth.regionMatches(true, 0, "Bearer ", 0, 7);
    }
}
