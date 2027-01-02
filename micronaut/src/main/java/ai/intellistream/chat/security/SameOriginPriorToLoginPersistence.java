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
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.util.StringUtils;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.http.cookie.SameSite;
import io.micronaut.security.config.RedirectConfigurationProperties;
import io.micronaut.security.errors.CookiePriorToLoginPersistence;
import io.micronaut.security.errors.PriorToLoginPersistence;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/**
 * Replaces Micronaut's default {@link CookiePriorToLoginPersistence} with strict same-origin
 * validation on BOTH save and restore, Base64URL encoding for RFC 6265 {@code Set-Cookie} safety
 * (so valid URIs containing {@code ,} or {@code ;} never throw in Netty's strict cookie encoder),
 * and {@code Secure} behind TLS-terminating reverse proxies via
 * {@link SecurityHeadersFilter#isEffectivelyHttps}.
 */
@Singleton
@Replaces(CookiePriorToLoginPersistence.class)
@Requires(property = RedirectConfigurationProperties.PREFIX + ".prior-to-login", value = StringUtils.TRUE)
public final class SameOriginPriorToLoginPersistence
        implements PriorToLoginPersistence<HttpRequest<?>, MutableHttpResponse<?>> {

    public static final String COOKIE_NAME = "ORIGINAL_URI";
    private static final Duration COOKIE_TTL = Duration.ofMinutes(5);
    private static final int MAX_ENCODED_COOKIE_LEN = 3072;
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    @Override
    public void onUnauthorized(HttpRequest<?> request, MutableHttpResponse<?> response) {
        String safe = sameOriginTarget(request.getUri());
        if (safe == null) {
            return;
        }
        String encoded = encodeTarget(safe);
        Cookie cookie = Cookie.of(COOKIE_NAME, encoded)
                .path("/")
                .httpOnly(true)
                .sameSite(SameSite.Lax)
                .secure(SecurityHeadersFilter.isEffectivelyHttps(request))
                .maxAge(COOKIE_TTL);
        response.cookie(cookie);
    }

    @Override
    public Optional<URI> getOriginalUri(HttpRequest<?> request, MutableHttpResponse<?> response) {
        var existing = request.getCookies().findCookie(COOKIE_NAME);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        Cookie clear = Cookie.of(COOKIE_NAME, "")
                .path("/")
                .httpOnly(true)
                .sameSite(SameSite.Lax)
                .secure(SecurityHeadersFilter.isEffectivelyHttps(request))
                .maxAge(0);
        response.cookie(clear);

        String decoded = decodeTarget(existing.get().getValue());
        String safe = sameOriginTarget(decoded);
        if (safe == null) {
            return Optional.empty();
        }
        return Optional.of(URI.create(safe));
    }

    public static String encodeTarget(String safeTarget) {
        return B64_URL.encodeToString(safeTarget.getBytes(StandardCharsets.UTF_8));
    }

    public static @Nullable String decodeTarget(@Nullable String encoded) {
        if (encoded == null || encoded.isBlank() || encoded.length() > MAX_ENCODED_COOKIE_LEN) {
            return null;
        }
        try {
            return new String(B64_URL_DECODER.decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    public static @Nullable String sameOriginTarget(@Nullable URI uri) {
        if (uri == null) return null;
        if (uri.getScheme() != null || uri.getRawAuthority() != null) {
            return null;
        }
        return sameOriginTarget(uri.toString());
    }

    /**
     * Accepts only strictly relative single-slash UI paths (no scheme, no authority, no leading
     * {@code //} or {@code /\}, no CR/LF, and never {@code /api}, {@code /ws}, {@code /mcp}, or
     * {@code /actuator}).
     */
    public static @Nullable String sameOriginTarget(@Nullable String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 2048) {
            return null;
        }
        if (raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0 || raw.indexOf('\\') >= 0) {
            return null;
        }
        if (!raw.startsWith("/") || raw.startsWith("//")) {
            return null;
        }
        URI parsed;
        try {
            parsed = URI.create(raw);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
        if (parsed.getScheme() != null || parsed.getHost() != null || parsed.getRawAuthority() != null) {
            return null;
        }
        String path = parsed.getPath();
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            return null;
        }
        if (path.equals("/api") || path.startsWith("/api/")
                || path.equals("/ws") || path.startsWith("/ws/")
                || path.equals("/mcp") || path.startsWith("/mcp/")
                || path.equals("/actuator") || path.startsWith("/actuator/")
                || path.equals("/no-workspace")
                || path.equals("/workspaces/switch")) {
            return null;
        }
        return raw;
    }
}
