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
import io.micronaut.http.HttpRequest;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Centralized, configurable trusted reverse-proxy CIDR allowlist ({@code ichat.proxy.trusted-cidrs})
 * shared by {@link TrustedProxyHttpHostResolver}, {@link SecurityHeadersFilter},
 * {@link ProxyAwareCookieSessionStrategy}, {@code ApiKeyAuthenticationFetcher}, and
 * {@code ClientAddress}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Defaults to Tomcat {@code RemoteIpValve}'s internal-proxy ranges (loopback, RFC 1918,
 *       link-local, CGNAT {@code 100.64.0.0/10}, IPv6 ULA {@code fc00::/7}) for drop-in reverse-proxy
 *       compatibility; operators in shared VPC/Kubernetes networks should narrow
 *       {@code ichat.proxy.trusted-cidrs} to their exact ingress/proxy CIDR(s) or {@code "none"}
 *       when exposed directly without a reverse proxy.</li>
 *   <li>Parses IP literals strictly via {@link InetAddress#ofLiteral(String)} — never triggers DNS.</li>
 *   <li>Resolves {@code X-Forwarded-Proto}, {@code X-Forwarded-Host}, and {@code X-Forwarded-Port}
 *       from the <b>rightmost</b> comma-separated hop across all header lines ({@link #joinedHeader}
 *       + {@link #lastHop}) so a client-injected leftmost value (or duplicate header line) cannot
 *       override a proxy that appends rather than overwrites. In multi-proxy chains, the final
 *       trusted proxy hop must therefore forward the client-facing scheme, host, and port (matching
 *       standard nginx {@code proxy_set_header} / HAProxy {@code http-request set-header}).</li>
 *   <li>Walks {@code X-Forwarded-For} right-to-left across all header lines past trusted proxies to
 *       find the true client IP, ignoring the header completely when the immediate socket peer is
 *       untrusted.</li>
 * </ul>
 */
@Singleton
public final class TrustedProxyPolicy {

    public static final int MAX_IP_LITERAL_LEN = 45;
    public static final String DEFAULT_TRUSTED_CIDRS =
            "127.0.0.0/8,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,"
                    + "100.64.0.0/10,::1/128,fe80::/10,fc00::/7";

    private static final TrustedProxyPolicy DEFAULT = parse(DEFAULT_TRUSTED_CIDRS);
    private static final AtomicReference<TrustedProxyPolicy> ACTIVE = new AtomicReference<>(DEFAULT);

    private final List<CidrBlock> cidrs;

    private TrustedProxyPolicy(List<CidrBlock> cidrs) {
        this.cidrs = List.copyOf(cidrs);
    }

    @Inject
    public TrustedProxyPolicy(
            @Value("${ichat.proxy.trusted-cidrs:}") @Nullable String trustedCidrsCsv) {
        this(parseBlocks(trustedCidrsCsv));
        ACTIVE.set(this);
    }

    @PreDestroy
    void resetActive() {
        ACTIVE.compareAndSet(this, DEFAULT);
    }

    /** Returns the built-in default policy (Tomcat {@code RemoteIpValve} private/loopback ranges). */
    public static TrustedProxyPolicy defaults() {
        return DEFAULT;
    }

    /**
     * Returns the active DI-configured policy when running inside a Micronaut context, or
     * {@link #defaults()} in standalone unit tests.
     */
    public static TrustedProxyPolicy active() {
        return ACTIVE.get();
    }

    /**
     * Parses a comma-separated CIDR allowlist (or {@code "none"} for empty trust, or blank for
     * {@link #DEFAULT_TRUSTED_CIDRS}). Fails fast with {@link IllegalArgumentException} on invalid
     * entries so misconfigurations are caught at startup.
     */
    public static TrustedProxyPolicy parse(@Nullable String csv) {
        return new TrustedProxyPolicy(parseBlocks(csv));
    }

    public boolean isTrusted(@Nullable InetSocketAddress remote) {
        if (remote == null || remote.getAddress() == null) {
            return false;
        }
        return isTrusted(remote.getAddress());
    }

    public boolean isTrusted(@Nullable InetAddress addr) {
        if (addr == null || cidrs.isEmpty()) {
            return false;
        }
        byte[] bytes = addr.getAddress();
        for (CidrBlock cidr : cidrs) {
            if (cidr.matches(bytes)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the transport itself is TLS or a trusted reverse proxy terminated TLS and forwarded
     * {@code X-Forwarded-Proto: https} as the rightmost hop across all header lines.
     */
    public boolean isEffectivelyHttps(@Nullable HttpRequest<?> request) {
        if (request == null) {
            return false;
        }
        if (request.isSecure()) {
            return true;
        }
        if (!isTrusted(request.getRemoteAddress())) {
            return false;
        }
        String proto = lastHop(joinedHeader(request, "X-Forwarded-Proto"));
        return "https".equalsIgnoreCase(proto);
    }

    /**
     * Resolves the client IP literal, walking {@code X-Forwarded-For} right-to-left across all
     * header lines past trusted reverse proxies ONLY when the immediate socket peer is trusted.
     * Returns {@code null} only when the request itself has no peer address.
     */
    public @Nullable String resolveClientIp(@Nullable HttpRequest<?> request) {
        if (request == null) {
            return null;
        }
        var remote = request.getRemoteAddress();
        String fallback = (remote != null && remote.getAddress() != null)
                ? normalizeLiteral(remote.getAddress())
                : null;
        if (!isTrusted(remote)) {
            return fallback;
        }
        String xff = joinedHeader(request, "X-Forwarded-For");
        if (xff == null || xff.isBlank()) {
            return fallback;
        }
        String[] parts = xff.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i].trim();
            if (candidate.isEmpty()) {
                continue;
            }
            InetAddress addr = parseIpLiteral(candidate);
            if (addr == null) {
                return fallback;
            }
            if (!isTrusted(addr)) {
                return normalizeLiteral(addr);
            }
        }
        return fallback;
    }

    /**
     * Returns all values of {@code headerName} joined with {@code ','} in wire order so proxies
     * that append a second header line (e.g. HAProxy {@code option forwardfor}) are not shadowed
     * by a client-injected first line. Falls back to {@code headers.get(headerName)} when
     * {@code getAll} is empty (e.g. minimal Mockito mocks in unit tests).
     */
    public static @Nullable String joinedHeader(@Nullable HttpRequest<?> request, String headerName) {
        if (request == null) {
            return null;
        }
        var headers = request.getHeaders();
        if (headers == null) {
            return null;
        }
        List<String> all = headers.getAll(headerName);
        if (all != null && !all.isEmpty()) {
            return all.size() == 1 ? all.getFirst() : String.join(",", all);
        }
        return headers.get(headerName);
    }

    /**
     * Extracts the rightmost non-blank comma-separated entry from a forwarded header
     * ({@code X-Forwarded-Proto}, {@code X-Forwarded-Host}, {@code X-Forwarded-Port}).
     *
     * <p>Proxies that append rather than overwrite place their own authoritative value at the end,
     * while any client-spoofed value sits on the left; reading from the right prevents client spoofing.
     */
    public static @Nullable String lastHop(@Nullable String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        int end = headerValue.length();
        while (end > 0) {
            int comma = headerValue.lastIndexOf(',', end - 1);
            String segment = headerValue.substring(comma + 1, end).trim();
            if (!segment.isEmpty()) {
                return segment;
            }
            if (comma < 0) {
                break;
            }
            end = comma;
        }
        return null;
    }

    /**
     * Parses strictly numeric IPv4/IPv6 literals via {@link InetAddress#ofLiteral(String)} so
     * attacker-supplied hostnames in {@code X-Forwarded-For} can never trigger blocking DNS lookups
     * on the Netty event loop.
     */
    public static @Nullable InetAddress parseIpLiteral(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.strip();
        if (s.length() > 2 && s.charAt(0) == '[' && s.charAt(s.length() - 1) == ']') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.isEmpty() || s.length() > MAX_IP_LITERAL_LEN || s.indexOf('%') >= 0) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(s);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static @Nullable String normalizeLiteral(InetAddress addr) {
        String text = addr.getHostAddress();
        return text != null && text.length() <= MAX_IP_LITERAL_LEN ? text : null;
    }

    private static List<CidrBlock> parseBlocks(@Nullable String csv) {
        String effective = (csv == null || csv.isBlank()) ? DEFAULT_TRUSTED_CIDRS : csv.trim();
        if ("none".equalsIgnoreCase(effective)) {
            return List.of();
        }
        String[] entries = effective.split(",");
        List<CidrBlock> blocks = new ArrayList<>(entries.length);
        for (String raw : entries) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            blocks.add(CidrBlock.parse(token));
        }
        if (blocks.isEmpty()) {
            throw new IllegalArgumentException(
                    "ichat.proxy.trusted-cidrs must list at least one valid IP/CIDR or 'none'");
        }
        return blocks;
    }

    private record CidrBlock(byte[] networkBytes, int prefixLength) {

        static CidrBlock parse(String token) {
            int slash = token.indexOf('/');
            String ipPart = slash >= 0 ? token.substring(0, slash).trim() : token;
            InetAddress addr = parseIpLiteral(ipPart);
            if (addr == null) {
                throw new IllegalArgumentException("Invalid IP literal in ichat.proxy.trusted-cidrs: '" + token + "'");
            }
            int maxBits = (addr instanceof Inet4Address) ? 32
                    : (addr instanceof Inet6Address) ? 128 : -1;
            if (maxBits < 0) {
                throw new IllegalArgumentException("Unsupported IP address family in CIDR: '" + token + "'");
            }
            int prefix = maxBits;
            if (slash >= 0) {
                String prefixPart = token.substring(slash + 1).trim();
                try {
                    prefix = Integer.parseInt(prefixPart);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Invalid CIDR prefix length in '" + token + "'", ex);
                }
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalArgumentException(
                            "CIDR prefix length out of range (0.." + maxBits + ") in '" + token + "'");
                }
            }
            byte[] bytes = addr.getAddress();
            byte[] masked = new byte[bytes.length];
            int fullBytes = prefix / 8;
            int remBits = prefix % 8;
            System.arraycopy(bytes, 0, masked, 0, fullBytes);
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                masked[fullBytes] = (byte) (bytes[fullBytes] & mask);
            }
            return new CidrBlock(masked, prefix);
        }

        boolean matches(byte[] candidate) {
            if (candidate.length != networkBytes.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != networkBytes[i]) {
                    return false;
                }
            }
            int remBits = prefixLength % 8;
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (candidate[fullBytes] & mask) == (networkBytes[fullBytes] & mask);
            }
            return true;
        }
    }
}
