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

package ai.intellistream.chat.secretshare;

import ai.intellistream.chat.config.SecurityHeadersFilter;
import io.micronaut.http.HttpRequest;
import org.jspecify.annotations.Nullable;

import java.net.InetAddress;

/**
 * Validated IPv4/IPv6 literal extraction for anonymous secret openers. Never touches DNS.
 */
public final class ClientAddress {

    private ClientAddress() {}

    static final int MAX_LENGTH = 45;

    public static @Nullable String literalOrNull(@Nullable String raw) {
        if (raw == null) return null;
        var s = raw.strip();
        if (s.length() > 2 && s.charAt(0) == '[' && s.charAt(s.length() - 1) == ']') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.isEmpty() || s.length() > MAX_LENGTH || s.indexOf('%') >= 0) {
            return null;
        }
        try {
            var text = InetAddress.ofLiteral(s).getHostAddress();
            return text.length() <= MAX_LENGTH ? text : null;
        } catch (IllegalArgumentException notALiteral) {
            return null;
        }
    }

    /**
     * Resolves the client's IP literal, walking {@code X-Forwarded-For} right-to-left past trusted
     * internal reverse proxies only when the direct socket peer is a trusted proxy (matching
     * {@code ApiKeyAuthenticationFetcher.resolveClientIp}).
     */
    public static @Nullable String fromRequest(@Nullable HttpRequest<?> request) {
        if (request == null) return null;
        var remote = request.getRemoteAddress();
        String fallback = (remote != null && remote.getAddress() != null)
                ? literalOrNull(remote.getAddress().getHostAddress()) : null;
        if (!SecurityHeadersFilter.isTrustedProxyAddress(remote)) {
            return fallback;
        }
        String xff = request.getHeaders().get("X-Forwarded-For");
        if (xff == null || xff.isBlank()) {
            return fallback;
        }
        String[] parts = xff.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = literalOrNull(parts[i]);
            if (candidate == null) {
                return fallback;
            }
            InetAddress addr = InetAddress.ofLiteral(candidate);
            if (!SecurityHeadersFilter.isTrustedProxy(addr)) {
                return candidate;
            }
        }
        return fallback;
    }
}
