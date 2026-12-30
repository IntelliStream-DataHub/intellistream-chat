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
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ResponseFilter;
import io.micronaut.http.annotation.ServerFilter;
import io.micronaut.http.body.ByteBody;
import io.micronaut.http.body.CloseableAvailableByteBody;
import io.micronaut.http.body.CloseableByteBody;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.http.cookie.SameSite;
import io.micronaut.http.filter.ServerFilterPhase;
import io.micronaut.http.server.netty.NettyHttpRequest;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import org.jspecify.annotations.Nullable;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Double-submit cookie CSRF protection + Bearer-vs-Session isolation (matching Spring's two
 * filter chains):
 * <ul>
 *   <li>Runs after {@link SecurityFilter} and {@code SuspensionEnforcementFilter} so it inspects
 *       the resolved {@link Authentication}, never just a raw {@code Authorization: Bearer} header.</li>
 *   <li>Refuses requests carrying {@code Authorization: Bearer ...} that fell back to a cookie
 *       session (e.g. a bogus/revoked Bearer header + session cookie).</li>
 *   <li>Exempts CSRF strictly by Java type ({@link ApiKeyAuthentication} or
 *       {@link BearerJwtAuthentication}) paired with an {@code Authorization: Bearer} header.</li>
 *   <li>Accepts the CSRF token from {@code X-XSRF-TOKEN} header OR (for HTML forms like
 *       {@code POST /logout}) the {@code _csrf} form parameter via non-destructive
 *       {@link ByteBody#split} capped at 64 KiB.</li>
 *   <li>Skips setting {@code XSRF-TOKEN} on static assets, {@code /actuator/health},
 *       {@code /branding/**}, and one-time secret links ({@code /s/**}).</li>
 * </ul>
 */
@ServerFilter("/**")
public final class CsrfProtectionFilter implements Ordered {

    public static final String COOKIE_NAME = "XSRF-TOKEN";
    public static final String HEADER_NAME = "X-XSRF-TOKEN";
    public static final String FORM_PARAM_NAME = "_csrf";
    private static final long MAX_CSRF_FORM_BYTES = 65_536L;

    private static final Set<HttpMethod> SAFE_METHODS = Set.of(
            HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE);
    private static final java.util.regex.Pattern SECRET_LINK_POST =
            java.util.regex.Pattern.compile("^/api/secrets/[A-Za-z0-9_-]{22}/(status|open)$");
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    @Override
    public int getOrder() {
        return ServerFilterPhase.SECURITY.after() + 10;
    }

    @RequestFilter
    public @Nullable CompletableFuture<@Nullable HttpResponse<?>> filterCsrf(HttpRequest<?> request) {
        var pre = validateBeforeBody(request);
        if (pre.done()) {
            return pre.denial() == null ? null : CompletableFuture.completedFuture(pre.denial());
        }
        String cookieToken = pre.cookieToken();

        // Non-destructive ByteBody split for HTML <form> POSTs (e.g. POST /logout) capped at 64 KiB.
        // Reject missing/unknown Content-Length (e.g. Transfer-Encoding: chunked) up front so an
        // unauthenticated caller cannot force split.buffer() to buffer beyond MAX_CSRF_FORM_BYTES.
        if (request instanceof NettyHttpRequest<?> nettyReq) {
            long contentLength = request.getContentLength();
            boolean hasTransferEncoding = request.getHeaders().get(HttpHeaders.TRANSFER_ENCODING) != null;
            var byteBody = nettyReq.byteBody();
            var expected = byteBody.expectedLength();
            if (hasTransferEncoding
                    || contentLength < 0
                    || contentLength > MAX_CSRF_FORM_BYTES
                    || expected.isEmpty()
                    || expected.getAsLong() < 0
                    || expected.getAsLong() > MAX_CSRF_FORM_BYTES) {
                return CompletableFuture.completedFuture(
                        HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")));
            }
            CloseableByteBody split = byteBody.split(ByteBody.SplitBackpressureMode.FASTEST);
            return split.buffer().handle((available, err) -> {
                if (err != null || available == null) {
                    if (available != null) available.close();
                    return checkTokens(cookieToken, null);
                }
                try (CloseableAvailableByteBody body = available) {
                    if (body.length() > MAX_CSRF_FORM_BYTES) {
                        return checkTokens(cookieToken, null);
                    }
                    return checkTokens(cookieToken, extractFormCsrf(body.toString(StandardCharsets.UTF_8)));
                }
            });
        }

        HttpResponse<?> denial = checkTokens(cookieToken, extractTokenFromBodyMap(request));
        return denial == null ? null : CompletableFuture.completedFuture(denial);
    }

    /** Synchronous helper sharing the exact pre-body logic used by {@link #filterCsrf}. */
    public @Nullable HttpResponse<?> enforceCsrf(HttpRequest<?> request) {
        var pre = validateBeforeBody(request);
        if (pre.done()) {
            return pre.denial();
        }
        return checkTokens(pre.cookieToken(), extractTokenFromBodyMap(request));
    }

    private record PreBodyResult(boolean done, @Nullable HttpResponse<?> denial, @Nullable String cookieToken) {}

    private static PreBodyResult validateBeforeBody(HttpRequest<?> request) {
        var auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        boolean bearerHeader = hasBearerAuthorization(request);
        boolean statelessBearerAuth = isStatelessBearerAuthentication(auth, bearerHeader);

        if (bearerHeader && auth != null && !statelessBearerAuth) {
            return new PreBodyResult(true, HttpResponse.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Invalid bearer credential")), null);
        }
        if (SAFE_METHODS.contains(request.getMethod()) || statelessBearerAuth || isCsrfExemptPath(request)) {
            return new PreBodyResult(true, null, null);
        }
        String cookieToken = request.getCookies().findCookie(COOKIE_NAME)
                .map(Cookie::getValue)
                .orElse(null);
        if (cookieToken == null || cookieToken.isBlank()) {
            return new PreBodyResult(true,
                    HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")), null);
        }
        String headerToken = request.getHeaders().get(HEADER_NAME);
        if (headerToken != null && !headerToken.isBlank()) {
            return new PreBodyResult(true, checkTokens(cookieToken, headerToken), null);
        }
        boolean isForm = request.getContentType()
                .map(ct -> ct.matches(MediaType.APPLICATION_FORM_URLENCODED_TYPE))
                .orElse(false);
        if (!isForm) {
            return new PreBodyResult(true,
                    HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")), null);
        }
        return new PreBodyResult(false, null, cookieToken);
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

    private static @Nullable HttpResponse<?> checkTokens(@Nullable String cookieToken,
                                                         @Nullable String presentedToken) {
        if (cookieToken == null || cookieToken.isBlank() || presentedToken == null || presentedToken.isBlank()) {
            return HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token"));
        }
        if (!MessageDigest.isEqual(
                cookieToken.getBytes(StandardCharsets.UTF_8),
                presentedToken.getBytes(StandardCharsets.UTF_8))) {
            return HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Invalid CSRF token"));
        }
        return null;
    }

    static @Nullable String extractFormCsrf(@Nullable String encodedForm) {
        if (encodedForm == null || encodedForm.isEmpty()) return null;
        try {
            for (String pair : encodedForm.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                if (FORM_PARAM_NAME.equals(key)) {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
        } catch (IllegalArgumentException malformedPercentEncoding) {
            return null;
        }
        return null;
    }

    private static @Nullable String extractTokenFromBodyMap(HttpRequest<?> request) {
        return request.getBody(Map.class)
                .map(map -> map.get(FORM_PARAM_NAME))
                .map(val -> {
                    if (val instanceof String s) return s;
                    if (val instanceof java.util.List<?> list && !list.isEmpty() && list.getFirst() instanceof String s) {
                        return s;
                    }
                    return null;
                })
                .orElse(null);
    }

    private static boolean isStatelessBearerAuthentication(@Nullable Authentication auth,
                                                           boolean bearerHeader) {
        if (!bearerHeader || auth == null) {
            return false;
        }
        return auth instanceof ApiKeyAuthentication || auth instanceof BearerJwtAuthentication;
    }

    private static boolean isCsrfExemptPath(HttpRequest<?> request) {
        if (request.getMethod() != HttpMethod.POST) return false;
        String path = request.getPath();
        return path != null && SECRET_LINK_POST.matcher(path).matches();
    }

    private static boolean isNonCsrfPath(String path) {
        if (path == null) return false;
        return path.equals("/actuator/health")
                || path.equals("/openapi.yaml")
                || path.equals("/api-docs")
                || path.startsWith("/js/")
                || path.startsWith("/css/")
                || path.startsWith("/img/")
                || path.startsWith("/fonts/")
                || path.startsWith("/branding/")
                || path.equals("/s")
                || path.startsWith("/s/");
    }

    static boolean hasBearerAuthorization(HttpRequest<?> request) {
        String auth = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
        return auth != null && auth.length() > 7 && auth.regionMatches(true, 0, "Bearer ", 0, 7);
    }
}
