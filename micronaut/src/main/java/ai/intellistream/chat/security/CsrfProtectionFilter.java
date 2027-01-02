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

import ai.intellistream.chat.config.TrustedProxyPolicy;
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
import jakarta.inject.Inject;
import org.jspecify.annotations.Nullable;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * Double-submit cookie CSRF protection + Bearer-vs-Session isolation (matching Spring's two
 * filter chains).
 *
 * <p><b>Filter ordering ({@code SECURITY.after() + 10}):</b> executes strictly after
 * {@link SecurityFilter}, {@link TenantResolutionFilter} ({@code after() - 5}), and
 * {@code SuspensionEnforcementFilter} ({@code after()}) so it inspects both the resolved
 * {@link Authentication} type and the active {@link TenantContext}.
 *
 * <p><b>Security invariants:</b>
 * <ul>
 *   <li>Refuses requests carrying {@code Authorization: Bearer ...} that fell back to a cookie
 *       session (e.g. a bogus/revoked Bearer header + session cookie) with {@code 401}, even on
 *       safe methods.</li>
 *   <li>Restricts {@link ApiKeyAuthentication} strictly to programmatic endpoints ({@code /api/**},
 *       {@code /mcp/**}, {@code /ws/**}, health/docs/assets), never browser UI routes.</li>
 *   <li>Exempts CSRF strictly by Java type ({@link ApiKeyAuthentication} or
 *       {@link BearerJwtAuthentication}) paired with an {@code Authorization: Bearer} header.</li>
 *   <li>Accepts the CSRF token from {@code X-XSRF-TOKEN} header OR (for HTML forms like
 *       {@code POST /logout}) the {@code _csrf} form parameter via non-destructive
 *       {@link ByteBody#split} capped at 64 KiB (requiring explicit bounded {@code Content-Length}
 *       without {@code Transfer-Encoding: chunked} to prevent unbounded memory buffering).</li>
 *   <li>Skips setting {@code XSRF-TOKEN} on static assets, {@code /actuator/health},
 *       {@code /branding/**}, and one-time secret links ({@code /s/**}).</li>
 * </ul>
 */
@ServerFilter("/**")
public final class CsrfProtectionFilter implements Ordered {

    public static final String COOKIE_NAME = "XSRF-TOKEN";
    public static final String HEADER_NAME = "X-XSRF-TOKEN";
    public static final String FORM_PARAM_NAME = "_csrf";
    public static final String ATTR_CSRF_TOKEN = "ichat.csrf.token";
    private static final String ATTR_CSRF_MINTED = "ichat.csrf.minted";
    private static final long MAX_CSRF_FORM_BYTES = 65_536L;
    private static final long MAX_CSRF_MULTIPART_BYTES = 5L * 1024 * 1024;
    private static final java.util.regex.Pattern VALID_CSRF_TOKEN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{16,128}$");

    /** View-model representation matching Spring's {@code CsrfToken} ({@code _csrf.token}, {@code _csrf.headerName}). */
    public record CsrfTokenView(String token, String headerName, String parameterName) {}

    private static final Set<HttpMethod> SAFE_METHODS = Set.of(
            HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE);
    private static final java.util.regex.Pattern SECRET_LINK_POST =
            java.util.regex.Pattern.compile("^/api/secrets/[A-Za-z0-9_-]{22}/(status|open)$");
    private static final java.util.regex.Pattern MULTIPART_CSRF_NAME =
            java.util.regex.Pattern.compile("(?i)(?:^|[;\\s])name=(?:\"_csrf\"|_csrf(?:\\s*;|$|\\r|\\n))");
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private final TrustedProxyPolicy trustedProxyPolicy;

    public CsrfProtectionFilter() {
        this(TrustedProxyPolicy.defaults());
    }

    @Inject
    public CsrfProtectionFilter(TrustedProxyPolicy trustedProxyPolicy) {
        this.trustedProxyPolicy = Objects.requireNonNull(trustedProxyPolicy, "trustedProxyPolicy");
    }

    @Override
    public int getOrder() {
        return ServerFilterPhase.SECURITY.after() + 10;
    }

    @RequestFilter
    public @Nullable CompletableFuture<@Nullable HttpResponse<?>> filterCsrf(HttpRequest<?> request) {
        var pre = validateBeforeBody(request);
        if (pre.done()) {
            if (pre.denial() == null) {
                prepareRequestToken(request);
                return null;
            }
            return CompletableFuture.completedFuture(pre.denial());
        }
        String cookieToken = pre.cookieToken();
        boolean multipart = pre.multipart();
        long maxBytes = multipart ? MAX_CSRF_MULTIPART_BYTES : MAX_CSRF_FORM_BYTES;

        // Non-destructive ByteBody split for HTML <form> POSTs (e.g. POST /logout, POST /admin/logo).
        // Reject missing/unknown Content-Length (e.g. Transfer-Encoding: chunked) up front so an
        // unauthenticated caller cannot force split.buffer() to buffer beyond the cap.
        if (request instanceof NettyHttpRequest<?> nettyReq) {
            long contentLength = request.getContentLength();
            boolean hasTransferEncoding = request.getHeaders().get(HttpHeaders.TRANSFER_ENCODING) != null;
            var byteBody = nettyReq.byteBody();
            var expected = byteBody.expectedLength();
            if (hasTransferEncoding
                    || contentLength < 0
                    || contentLength > maxBytes
                    || expected.isEmpty()
                    || expected.getAsLong() < 0
                    || expected.getAsLong() > maxBytes) {
                return CompletableFuture.completedFuture(
                        HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")));
            }
            String boundary = multipart ? extractBoundary(request.getHeaders().get(HttpHeaders.CONTENT_TYPE)) : null;
            if (multipart && boundary == null) {
                return CompletableFuture.completedFuture(
                        HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")));
            }
            CloseableByteBody split = byteBody.split(ByteBody.SplitBackpressureMode.FASTEST);
            var chCtx = nettyReq.getChannelHandlerContext();
            var buffered = split.buffer();
            BiFunction<CloseableAvailableByteBody, Throwable, @Nullable HttpResponse<?>> verify =
                    (available, err) -> {
                        if (err != null || available == null) {
                            if (available != null) available.close();
                            return checkTokens(cookieToken, null);
                        }
                        try (CloseableAvailableByteBody body = available) {
                            if (body.length() > maxBytes) {
                                return checkTokens(cookieToken, null);
                            }
                            String presented = multipart
                                    ? extractMultipartCsrf(body.toByteArray(), boundary)
                                    : extractFormCsrf(body.toString(StandardCharsets.UTF_8));
                            return checkTokens(cookieToken, presented);
                        }
                    };
            // Always resume asynchronously on the Netty event loop so FilterRunner / FormRouteCompleter
            // never re-enter BaseSharedBuffer.subscribe0() while subscribeFull0() still holds working=true
            // (which happens whenever an upstream async filter like TenantResolutionFilter shifts off the
            // event loop and the form body finishes arriving before split.buffer() subscribes).
            return chCtx != null
                    ? buffered.handleAsync(verify, chCtx.executor())
                    : buffered.handleAsync(verify);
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

    private record PreBodyResult(boolean done, @Nullable HttpResponse<?> denial,
                                 @Nullable String cookieToken, boolean multipart) {}

    private static PreBodyResult validateBeforeBody(HttpRequest<?> request) {
        var auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        boolean bearerHeader = hasBearerAuthorization(request);
        boolean statelessBearerAuth = isStatelessBearerAuthentication(auth, bearerHeader);

        if (bearerHeader && auth != null && !statelessBearerAuth) {
            return new PreBodyResult(true, HttpResponse.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Invalid bearer credential")), null, false);
        }
        // Personal API keys are strictly scoped to programmatic API/MCP/WS endpoints (matching
        // Spring's two-chain split), never browser HTML UI routes like /profile or /channels.
        if (auth instanceof ApiKeyAuthentication && !isApiKeyAllowedPath(request.getPath())) {
            return new PreBodyResult(true, HttpResponse.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "API keys cannot access browser UI routes")), null, false);
        }
        if (SAFE_METHODS.contains(request.getMethod()) || statelessBearerAuth || isCsrfExemptPath(request)) {
            return new PreBodyResult(true, null, null, false);
        }
        String cookieToken = request.getCookies().findCookie(COOKIE_NAME)
                .map(Cookie::getValue)
                .orElse(null);
        if (!isValidTokenFormat(cookieToken)) {
            return new PreBodyResult(true,
                    HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")), null, false);
        }
        String headerToken = request.getHeaders().get(HEADER_NAME);
        if (headerToken != null && !headerToken.isBlank()) {
            return new PreBodyResult(true, checkTokens(cookieToken, headerToken), null, false);
        }
        boolean isForm = request.getContentType()
                .map(ct -> ct.matches(MediaType.APPLICATION_FORM_URLENCODED_TYPE))
                .orElse(false);
        if (isForm) {
            return new PreBodyResult(false, null, cookieToken, false);
        }
        boolean isMultipart = request.getContentType()
                .map(ct -> ct.matches(MediaType.MULTIPART_FORM_DATA_TYPE))
                .orElse(false);
        // Multipart form CSRF extraction is restricted exclusively to authenticated workspace
        // admins of the active tenant posting to /admin/logo so anonymous/non-admin callers can
        // never trigger large multipart buffering, while oversized admin logo uploads (>256 KB,
        // up to 5 MB) still pass CSRF and receive the friendly PRG flash error instead of raw JSON 403.
        var tenant = request.getAttribute(TenantContext.REQUEST_ATTR, TenantContext.class).orElse(null);
        if (isMultipart && "/admin/logo".equals(request.getPath())
                && auth != null && CurrentUser.isWorkspaceAdmin(auth, tenant)) {
            return new PreBodyResult(false, null, cookieToken, true);
        }
        return new PreBodyResult(true,
                HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Missing CSRF token")), null, false);
    }

    /**
     * Ensures safe non-exempt browser requests have the CSRF token available in a request attribute
     * BEFORE Thymeleaf view rendering, so first-visit {@code <meta name="_csrf">}, hidden form
     * inputs, and the response {@code Set-Cookie: XSRF-TOKEN} all carry the exact same value.
     */
    private static void prepareRequestToken(HttpRequest<?> request) {
        if (!SAFE_METHODS.contains(request.getMethod()) || hasBearerAuthorization(request)) {
            return;
        }
        if (isNonCsrfPath(request.getPath())) {
            return;
        }
        String existing = request.getCookies().findCookie(COOKIE_NAME)
                .map(Cookie::getValue)
                .filter(CsrfProtectionFilter::isValidTokenFormat)
                .orElse(null);
        if (existing != null) {
            request.setAttribute(ATTR_CSRF_TOKEN, existing);
            return;
        }
        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        String fresh = B64_URL.encodeToString(bytes);
        request.setAttribute(ATTR_CSRF_TOKEN, fresh);
        request.setAttribute(ATTR_CSRF_MINTED, Boolean.TRUE);
    }

    @ResponseFilter
    public void ensureCsrfCookie(HttpRequest<?> request, MutableHttpResponse<?> response) {
        if (!SAFE_METHODS.contains(request.getMethod()) || hasBearerAuthorization(request)) {
            return;
        }
        if (isNonCsrfPath(request.getPath())) {
            return;
        }
        boolean minted = Boolean.TRUE.equals(request.getAttribute(ATTR_CSRF_MINTED, Boolean.class).orElse(false));
        if (!minted && request.getCookies().findCookie(COOKIE_NAME)
                .map(Cookie::getValue)
                .filter(CsrfProtectionFilter::isValidTokenFormat)
                .isPresent()) {
            return;
        }
        String token = request.getAttribute(ATTR_CSRF_TOKEN, String.class).orElse(null);
        if (token == null || token.isBlank()) {
            byte[] bytes = new byte[24];
            RNG.nextBytes(bytes);
            token = B64_URL.encodeToString(bytes);
        }
        Cookie cookie = Cookie.of(COOKIE_NAME, token)
                .path("/")
                .httpOnly(false)
                .sameSite(SameSite.Strict)
                .secure(trustedProxyPolicy.isEffectivelyHttps(request));
        response.cookie(cookie);
    }

    private static @Nullable HttpResponse<?> checkTokens(@Nullable String cookieToken,
                                                         @Nullable String presentedToken) {
        if (!isValidTokenFormat(cookieToken) || presentedToken == null || presentedToken.isBlank()) {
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

    static @Nullable String extractBoundary(@Nullable String contentType) {
        if (contentType == null) return null;
        for (String part : contentType.split(";")) {
            String trimmed = part.trim();
            if (trimmed.regionMatches(true, 0, "boundary=", 0, 9)) {
                String val = trimmed.substring(9).trim();
                if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                    val = val.substring(1, val.length() - 1);
                }
                return val.isEmpty() ? null : val;
            }
        }
        return null;
    }

    static @Nullable String extractMultipartCsrf(byte[] body, String boundary) {
        if (body == null || body.length == 0 || boundary == null || boundary.isEmpty()) return null;
        // ISO-8859-1 is a 1:1 byte-to-char mapping, safe even when another part holds binary PNG bytes.
        String raw = new String(body, StandardCharsets.ISO_8859_1);
        String delim = "--" + boundary;
        int pos = raw.indexOf(delim);
        while (pos >= 0) {
            int start = pos + delim.length();
            if (start + 2 <= raw.length() && raw.startsWith("--", start)) {
                break;
            }
            if (raw.startsWith("\r\n", start)) start += 2;
            else if (raw.startsWith("\n", start)) start += 1;
            int next = raw.indexOf(delim, start);
            if (next < 0) break;
            String part = raw.substring(start, next);
            int headerEnd = part.indexOf("\r\n\r\n");
            int sepLen = 4;
            if (headerEnd < 0) {
                headerEnd = part.indexOf("\n\n");
                sepLen = 2;
            }
            if (headerEnd > 0) {
                String headers = part.substring(0, headerEnd);
                if (MULTIPART_CSRF_NAME.matcher(headers).find()) {
                    String val = part.substring(headerEnd + sepLen);
                    if (val.endsWith("\r\n")) val = val.substring(0, val.length() - 2);
                    else if (val.endsWith("\n")) val = val.substring(0, val.length() - 1);
                    return val.trim();
                }
            }
            pos = next;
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

    private static boolean isApiKeyAllowedPath(@Nullable String path) {
        if (path == null) return false;
        return path.equals("/api") || path.startsWith("/api/")
                || path.equals("/mcp") || path.startsWith("/mcp/")
                || path.equals("/ws") || path.startsWith("/ws/")
                || path.equals("/logout")
                || path.equals("/actuator/health")
                || path.equals("/openapi.yaml")
                || path.equals("/api-docs")
                || path.startsWith("/branding/")
                || path.startsWith("/js/")
                || path.startsWith("/css/")
                || path.startsWith("/img/")
                || path.startsWith("/fonts/");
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

    static boolean isValidTokenFormat(@Nullable String token) {
        return token != null && VALID_CSRF_TOKEN.matcher(token).matches();
    }

    static boolean hasBearerAuthorization(HttpRequest<?> request) {
        String auth = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
        return auth != null && auth.length() > 7 && auth.regionMatches(true, 0, "Bearer ", 0, 7);
    }
}
