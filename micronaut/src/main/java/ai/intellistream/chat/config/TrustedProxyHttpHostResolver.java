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

import io.micronaut.context.BeanProvider;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.http.server.util.DefaultHttpHostResolver;
import io.micronaut.runtime.server.EmbeddedServer;
import jakarta.inject.Singleton;

import java.net.InetAddress;
import java.util.Locale;
import java.util.Optional;

/**
 * Replaces Micronaut's {@link DefaultHttpHostResolver} so {@code X-Forwarded-Proto},
 * {@code X-Forwarded-Host}, and {@code X-Forwarded-Port} are honoured <b>only</b> when the peer is
 * a trusted local/private reverse proxy ({@link SecurityHeadersFilter#isTrustedProxyAddress}).
 *
 * <p>Matches Tomcat's {@code RemoteIpValve} and the repository's documented nginx/HAProxy setups:
 * <ul>
 *   <li>Ignores RFC 7239 {@code Forwarded} completely, and ignores all {@code X-Forwarded-*}
 *       headers from untrusted public peers.</li>
 *   <li>For trusted proxies, extracts the client-facing (first) value from comma-separated
 *       multi-hop headers.</li>
 *   <li>Falls back to {@code Host} when {@code X-Forwarded-Host} is omitted (HAProxy parity).</li>
 *   <li>Gives explicit {@code X-Forwarded-Port} precedence over an embedded {@code Host:port}
 *       (matching Tomcat's {@code RemoteIpValve}), while never doubling ports when both match.</li>
 *   <li>Strictly validates host authority syntax (including bracketed IPv6 literals via
 *       {@link InetAddress#ofLiteral(String)}).</li>
 * </ul>
 */
@Singleton
@Replaces(DefaultHttpHostResolver.class)
public final class TrustedProxyHttpHostResolver extends DefaultHttpHostResolver {

    private final HttpServerConfiguration serverConfiguration;

    public TrustedProxyHttpHostResolver(HttpServerConfiguration serverConfiguration,
                                        BeanProvider<EmbeddedServer> embeddedServer) {
        super(serverConfiguration, embeddedServer);
        this.serverConfiguration = serverConfiguration;
    }

    @Override
    public String resolve(HttpRequest request) {
        if (request == null) {
            return validateHost(getEmbeddedHost());
        }
        String resolved = resolveRequestOrigin(request, serverConfiguration.getHostResolution())
                .orElseGet(this::getEmbeddedHost);
        return validateHost(resolved);
    }

    /**
     * Resolve the request's external {@code scheme://host[:port]} origin strictly from request
     * headers (with trusted-proxy {@code X-Forwarded-*} support). Returns {@link Optional#empty()}
     * when neither {@code X-Forwarded-Host} nor {@code Host} contains a valid authority, allowing
     * callers such as WebSocket origin verification to fail closed.
     */
    public static Optional<String> resolveRequestOrigin(
            HttpRequest<?> request,
            HttpServerConfiguration.HostResolutionConfiguration cfg) {
        if (request == null) {
            return Optional.empty();
        }
        String scheme = request.isSecure() ? "https" : "http";
        boolean trusted = SecurityHeadersFilter.isTrustedProxyAddress(request.getRemoteAddress());

        String rawHost;
        Integer explicitPort = null;

        if (trusted) {
            String protoHeader = (cfg != null && notBlank(cfg.getProtocolHeader()))
                    ? cfg.getProtocolHeader() : "X-Forwarded-Proto";
            String hostHeader = (cfg != null && notBlank(cfg.getHostHeader()))
                    ? cfg.getHostHeader() : "X-Forwarded-Host";
            String portHeader = (cfg != null && notBlank(cfg.getPortHeader()))
                    ? cfg.getPortHeader() : "X-Forwarded-Port";

            String forwardedProto = firstHop(request.getHeaders().get(protoHeader));
            if ("http".equalsIgnoreCase(forwardedProto) || "https".equalsIgnoreCase(forwardedProto)) {
                scheme = forwardedProto.toLowerCase(Locale.ROOT);
            }
            rawHost = firstHop(request.getHeaders().get(hostHeader));
            if (!notBlank(rawHost)) {
                rawHost = firstHop(request.getHeaders().get(HttpHeaders.HOST));
            }
            explicitPort = parsePort(firstHop(request.getHeaders().get(portHeader)));
        } else {
            // Untrusted peer: ignore Forwarded / X-Forwarded-* completely; use direct Host + transport scheme.
            rawHost = trimOrNull(request.getHeaders().get(HttpHeaders.HOST));
        }

        if (!notBlank(rawHost)) {
            return Optional.empty();
        }

        HostAndPort parsed = splitHostAndPort(rawHost);
        if (parsed == null) {
            return Optional.empty();
        }
        // Match Tomcat RemoteIpValve: explicit X-Forwarded-Port overrides an internal Host:port,
        // without ever doubling the port because splitHostAndPort stripped any embedded :port.
        Integer port = explicitPort != null ? explicitPort : parsed.port;
        return Optional.of(formatOrigin(scheme, parsed.host, port));
    }

    private record HostAndPort(String host, Integer port) {}

    private static HostAndPort splitHostAndPort(String raw) {
        String s = raw.trim();
        if (s.isEmpty() || hasInvalidAuthorityChars(s)) {
            return null;
        }
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) return null;
            String literal = s.substring(1, close);
            if (literal.indexOf('%') >= 0 || literal.indexOf('[') >= 0) {
                return null;
            }
            try {
                InetAddress.ofLiteral(literal);
            } catch (IllegalArgumentException ex) {
                return null;
            }
            String ipv6Host = "[" + literal + "]";
            String rest = s.substring(close + 1);
            if (rest.isEmpty()) {
                return new HostAndPort(ipv6Host, null);
            }
            if (rest.startsWith(":")) {
                Integer p = parsePort(rest.substring(1));
                return p != null ? new HostAndPort(ipv6Host, p) : null;
            }
            return null;
        }
        if (s.indexOf('[') >= 0 || s.indexOf(']') >= 0) {
            return null;
        }
        int firstColon = s.indexOf(':');
        if (firstColon < 0) {
            return new HostAndPort(s, null);
        }
        // Multiple colons without brackets cannot be a valid host:port authority
        if (s.indexOf(':', firstColon + 1) >= 0) {
            return null;
        }
        String host = s.substring(0, firstColon);
        Integer port = parsePort(s.substring(firstColon + 1));
        if (host.isEmpty() || port == null) {
            return null;
        }
        return new HostAndPort(host, port);
    }

    private static String formatOrigin(String scheme, String host, Integer port) {
        boolean isDefault = port == null
                || ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);
        return isDefault ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }

    private static String firstHop(String headerValue) {
        if (headerValue == null) return null;
        int comma = headerValue.indexOf(',');
        String first = (comma >= 0 ? headerValue.substring(0, comma) : headerValue).trim();
        return first.isEmpty() ? null : first;
    }

    private static String trimOrNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Integer parsePort(String raw) {
        if (!notBlank(raw)) return null;
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65535) ? p : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static boolean hasInvalidAuthorityChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F
                    || c == '/' || c == '\\' || c == '@' || c == '?' || c == '#') {
                return true;
            }
        }
        return false;
    }
}
