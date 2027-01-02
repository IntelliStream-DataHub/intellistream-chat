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

package ai.intellistream.chat.config;

import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.ResponseFilter;
import io.micronaut.http.annotation.ServerFilter;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;

/**
 * Applies the application's baseline security headers and strict CSP to every HTTP response.
 *
 * <p>Directives match the hardened Spring Boot {@code SecurityConfig} posture verbatim: same-origin
 * {@code connect-src 'self'} (no {@code ws:}/{@code wss:} scheme wildcards), {@code worker-src}
 * with {@code blob:} for backgrounded-tab heartbeats, explicit YouTube/Vimeo {@code frame-src},
 * {@code object-src 'none'}, {@code frame-ancestors 'none'}, and {@code form-action} scoped to
 * {@code 'self'} plus the configured Keycloak origin (required for Chromium RP-initiated logout).
 */
// Response filters run in reverse @Order order: HIGHEST_PRECEDENCE executes LAST on responses,
// after StaticAssetCacheFilter (LOWEST_PRECEDENCE) has already set Cache-Control on 2xx/304 assets.
@ServerFilter("/**")
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class SecurityHeadersFilter {

    private final String csp;

    public SecurityHeadersFilter(
            @Value("${ichat.security.keycloak.issuer-uri}")
            String keycloakIssuerUri) {
        String keycloakOrigin = originOf(keycloakIssuerUri);
        String formAction = keycloakOrigin.isEmpty() ? "form-action 'self'" : "form-action 'self' " + keycloakOrigin;
        this.csp = "default-src 'self'; "
                + "script-src 'self'; "
                + "worker-src 'self' blob:; "
                + "style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data: blob:; "
                + "font-src 'self' data:; "
                + "connect-src 'self'; "
                + "frame-src https://www.youtube.com https://www.youtube-nocookie.com https://player.vimeo.com; "
                + "object-src 'none'; "
                + "frame-ancestors 'none'; "
                + "base-uri 'self'; "
                + formAction;
    }

    @ResponseFilter
    public void addSecurityHeaders(HttpRequest<?> request, MutableHttpResponse<?> response) {
        var headers = response.getHeaders();
        if (!headers.contains("Content-Security-Policy")) {
            headers.add("Content-Security-Policy", csp);
        }
        if (!headers.contains("X-Content-Type-Options")) {
            headers.add("X-Content-Type-Options", "nosniff");
        }
        if (!headers.contains("X-Frame-Options")) {
            headers.add("X-Frame-Options", "DENY");
        }
        if (!headers.contains("Referrer-Policy")) {
            headers.add("Referrer-Policy", "strict-origin-when-cross-origin");
        }
        if (!headers.contains("X-XSS-Protection")) {
            headers.add("X-XSS-Protection", "0");
        }
        // Mirror Spring Security's default no-store headers on dynamic responses without overriding
        // explicit Cache-Control set by StaticAssetCacheFilter or file download controllers.
        if (!headers.contains(HttpHeaders.CACHE_CONTROL)) {
            headers.add(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, max-age=0, must-revalidate");
            headers.add(HttpHeaders.PRAGMA, "no-cache");
            headers.add(HttpHeaders.EXPIRES, "0");
        }
        if (isEffectivelyHttps(request)) {
            if (!headers.contains("Strict-Transport-Security")) {
                headers.add("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
            }
            // Ensure cookies emitted by framework internals (e.g. OAuth2 state/nonce/PKCE cookies
            // that inspect only request.isSecure()) also carry Secure behind a trusted TLS proxy.
            if (!request.isSecure()) {
                var setCookies = headers.getAll(HttpHeaders.SET_COOKIE);
                if (!setCookies.isEmpty()) {
                    boolean modified = false;
                    var hardened = new java.util.ArrayList<String>(setCookies.size());
                    for (String cookie : setCookies) {
                        if (!hasSecureAttribute(cookie)) {
                            hardened.add(cookie + "; Secure");
                            modified = true;
                        } else {
                            hardened.add(cookie);
                        }
                    }
                    if (modified) {
                        headers.remove(HttpHeaders.SET_COOKIE);
                        for (String cookie : hardened) {
                            headers.add(HttpHeaders.SET_COOKIE, cookie);
                        }
                    }
                }
            }
        }
    }

    private static boolean hasSecureAttribute(String setCookieHeader) {
        String[] parts = setCookieHeader.split(";");
        for (int i = 1; i < parts.length; i++) {
            if ("secure".equalsIgnoreCase(parts[i].trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the transport itself is TLS or a trusted local/private reverse proxy terminated TLS
     * and forwarded {@code X-Forwarded-Proto: https}. Public peers cannot spoof {@code X-Forwarded-Proto}.
     */
    public static boolean isEffectivelyHttps(HttpRequest<?> request) {
        if (request.isSecure()) {
            return true;
        }
        String proto = request.getHeaders().get("X-Forwarded-Proto");
        if (proto == null || proto.isBlank()) {
            return false;
        }
        // Multi-hop proxy chains send comma-separated schemes (client-facing hop first).
        int comma = proto.indexOf(',');
        String firstHop = (comma >= 0 ? proto.substring(0, comma) : proto).trim();
        if (!"https".equalsIgnoreCase(firstHop)) {
            return false;
        }
        return isTrustedProxyAddress(request.getRemoteAddress());
    }

    public static boolean isTrustedProxyAddress(InetSocketAddress remote) {
        if (remote == null || remote.getAddress() == null) {
            return false;
        }
        return isTrustedProxy(remote.getAddress());
    }

    /**
     * Matches Tomcat {@code RemoteIpValve}'s default internal-proxy ranges: loopback, RFC 1918
     * private, link-local, CGNAT ({@code 100.64.0.0/10}), and IPv6 ULA ({@code fc00::/7}).
     */
    public static boolean isTrustedProxy(InetAddress addr) {
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (addr instanceof Inet4Address && bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // RFC 6598 CGNAT: 100.64.0.0/10
            return b0 == 100 && (b1 & 0xC0) == 64;
        }
        if (addr instanceof Inet6Address && bytes.length == 16) {
            // RFC 4193 IPv6 Unique Local Address (ULA): fc00::/7
            return (bytes[0] & 0xFE) == 0xFC;
        }
        return false;
    }

    static String originOf(String issuerUri) {
        if (issuerUri == null || issuerUri.isBlank()) {
            return "";
        }
        try {
            URI u = URI.create(issuerUri.trim());
            if (u.getScheme() == null || u.getHost() == null) {
                return "";
            }
            return u.getPort() > 0
                    ? u.getScheme() + "://" + u.getHost() + ":" + u.getPort()
                    : u.getScheme() + "://" + u.getHost();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }
}
