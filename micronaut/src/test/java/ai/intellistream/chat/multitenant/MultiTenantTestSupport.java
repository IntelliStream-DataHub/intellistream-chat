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

package ai.intellistream.chat.multitenant;

import ai.intellistream.chat.security.KeycloakOpenIdAuthenticationMapper;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.security.KeycloakRolesFinder;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.session.Session;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared test infrastructure for the multi-tenant isolation integration test suite:
 * deterministic Keycloak org/user constants, an in-process RS256 JWKS + token-refresh mock
 * Keycloak server, a gated test-only OIDC session bootstrap controller, and a stateful cookie
 * {@link BrowserClient}.
 */
final class MultiTenantTestSupport {

    static final String ACME_ORG_ID = "10000000-0000-4000-8000-000000000001";
    static final String GLOBEX_ORG_ID = "10000000-0000-4000-8000-000000000002";

    static final String ACME_SLUG = "acme";
    static final String GLOBEX_SLUG = "globex";

    static final String ALICE_SUB = "sub-mt-alice";
    static final String BOB_SUB = "sub-mt-bob";
    static final String CAROL_SUB = "sub-mt-carol";
    static final String DAVE_SUB = "sub-mt-dave";
    static final String OUTSIDER_SUB = "sub-mt-outsider";

    static final String CLIENT_ID = "ichat-client";
    static final String CLIENT_SECRET = "test-oidc-secret";

    private MultiTenantTestSupport() {}

    static Map<String, Object> orgClaim(List<OrgSpec> orgs) {
        var map = new LinkedHashMap<String, Object>();
        for (OrgSpec spec : orgs) {
            map.put(spec.slug(), Map.of(
                    "id", spec.orgId(),
                    "groups", spec.admin()
                            ? List.of(KeycloakOrgClaimsParser.DEFAULT_ADMIN_GROUP)
                            : List.of("/members")));
        }
        return map;
    }

    static String encodeOrgSpecs(List<OrgSpec> orgs) {
        if (orgs == null || orgs.isEmpty()) {
            return "";
        }
        var sb = new StringBuilder();
        for (OrgSpec spec : orgs) {
            if (!sb.isEmpty()) sb.append(',');
            sb.append(spec.orgId()).append(':').append(spec.slug()).append(':')
                    .append(spec.admin() ? "admin" : "member");
        }
        return sb.toString();
    }

    record OrgSpec(String orgId, String slug, boolean admin) {
        static OrgSpec acmeAdmin() { return new OrgSpec(ACME_ORG_ID, ACME_SLUG, true); }
        static OrgSpec acmeMember() { return new OrgSpec(ACME_ORG_ID, ACME_SLUG, false); }
        static OrgSpec globexAdmin() { return new OrgSpec(GLOBEX_ORG_ID, GLOBEX_SLUG, true); }
        static OrgSpec globexMember() { return new OrgSpec(GLOBEX_ORG_ID, GLOBEX_SLUG, false); }
    }

    record TokenEndpointReply(int statusCode, String jsonBody) {}

    /**
     * Lightweight in-process Keycloak JWKS + OIDC token endpoint serving a fresh 2048-bit RS256
     * keypair so Micronaut's real JWT signature validator and {@code OidcSessionRefreshService}
     * execute full network/crypto paths against localhost without external containers.
     */
    static final class MockKeycloakServer implements AutoCloseable {
        private final HttpServer server;
        private final RSAKey rsaKey;
        private final RSASSASigner signer;
        private final String jwksJson;
        private final AtomicReference<Function<String, TokenEndpointReply>> tokenHandler =
                new AtomicReference<>(body -> new TokenEndpointReply(400, "{\"error\":\"invalid_grant\"}"));
        private final AtomicInteger tokenRequests = new AtomicInteger();

        MockKeycloakServer() throws Exception {
            this.rsaKey = new RSAKeyGenerator(2048)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256)
                    .keyID("mt-test-key-1")
                    .generate();
            this.signer = new RSASSASigner(rsaKey);
            this.jwksJson = new JWKSet(rsaKey.toPublicJWK()).toString();

            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/realms/ichat-realm/protocol/openid-connect/certs", this::handleJwks);
            this.server.createContext("/realms/ichat-realm/protocol/openid-connect/token", this::handleToken);
            this.server.start();
        }

        String issuerUri() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/realms/ichat-realm";
        }

        void setTokenHandler(Function<String, TokenEndpointReply> handler) {
            tokenHandler.set(handler);
        }

        int tokenRequestCount() {
            return tokenRequests.get();
        }

        String signJwt(String sub,
                       String username,
                       String email,
                       String displayName,
                       List<OrgSpec> orgs) {
            Instant now = Instant.now();
            var builder = new JWTClaimsSet.Builder()
                    .issuer(issuerUri())
                    .subject(sub)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(3600)))
                    .claim("azp", CLIENT_ID)
                    .claim("preferred_username", username)
                    .claim("email", email)
                    .claim("email_verified", Boolean.TRUE)
                    .claim("name", displayName)
                    .claim("realm_access", Map.of("roles", List.of("ichat-user")));
            if (orgs != null && !orgs.isEmpty()) {
                builder.claim(KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, orgClaim(orgs));
            }
            var header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .keyID(rsaKey.getKeyID())
                    .type(JOSEObjectType.JWT)
                    .build();
            var jwt = new SignedJWT(header, builder.build());
            try {
                jwt.sign(signer);
            } catch (JOSEException e) {
                throw new IllegalStateException("Failed to sign test JWT", e);
            }
            return jwt.serialize();
        }

        private void handleJwks(HttpExchange exchange) throws IOException {
            byte[] bytes = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        private void handleToken(HttpExchange exchange) throws IOException {
            tokenRequests.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            TokenEndpointReply reply = tokenHandler.get().apply(body);
            byte[] bytes = reply.jsonBody().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.statusCode(), bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /**
     * Stateful non-redirecting browser HTTP client tracking {@code SESSION}, {@code XSRF-TOKEN},
     * and any other cookies set by Netty so tests exercise exact browser flows (redirects, CSRF
     * headers/forms, stale-tab {@code X-Tenant}, and session invalidation).
     */
    static final class BrowserClient {
        private final String baseUrl;
        private final HttpClient http;
        private final Map<String, String> cookies = new LinkedHashMap<>();

        BrowserClient(int port) {
            this.baseUrl = "http://127.0.0.1:" + port;
            this.http = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        HttpResponse<String> loginSession(String sub,
                                          String username,
                                          String displayName,
                                          List<OrgSpec> orgs) throws Exception {
            return loginSession(sub, username, displayName, orgs, null, null);
        }

        HttpResponse<String> loginSession(String sub,
                                          String username,
                                          String displayName,
                                          List<OrgSpec> orgs,
                                          @Nullable String refreshToken,
                                          @Nullable Long lastRefreshAt) throws Exception {
            var q = new StringBuilder("/api/test-mt/session-login?sub=")
                    .append(enc(sub))
                    .append("&username=").append(enc(username))
                    .append("&displayName=").append(enc(displayName))
                    .append("&orgs=").append(enc(encodeOrgSpecs(orgs)));
            if (refreshToken != null) {
                q.append("&refreshToken=").append(enc(refreshToken));
            }
            if (lastRefreshAt != null) {
                q.append("&lastRefreshAt=").append(lastRefreshAt);
            }
            return get(q.toString(), Map.of());
        }

        HttpResponse<String> get(String path, Map<String, String> extraHeaders) throws Exception {
            var b = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
            applyCookiesAndHeaders(b, extraHeaders);
            return sendAndCaptureCookies(b.build());
        }

        HttpResponse<String> postForm(String path,
                                      Map<String, String> formFields,
                                      Map<String, String> extraHeaders) throws Exception {
            var encoded = new StringBuilder();
            String xsrf = cookies.get("XSRF-TOKEN");
            var fields = new LinkedHashMap<>(formFields);
            if (xsrf != null && !fields.containsKey("_csrf")) {
                fields.put("_csrf", xsrf);
            }
            for (var e : fields.entrySet()) {
                if (!encoded.isEmpty()) encoded.append('&');
                encoded.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
            }
            var b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header(HttpHeaders.CONTENT_TYPE, "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encoded.toString(), StandardCharsets.UTF_8));
            applyCookiesAndHeaders(b, extraHeaders);
            return sendAndCaptureCookies(b.build());
        }

        HttpResponse<String> postJson(String path,
                                      String jsonBody,
                                      Map<String, String> extraHeaders) throws Exception {
            var headers = new LinkedHashMap<>(extraHeaders);
            String xsrf = cookies.get("XSRF-TOKEN");
            if (xsrf != null && !headers.containsKey("X-XSRF-TOKEN")) {
                headers.put("X-XSRF-TOKEN", xsrf);
            }
            var b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header(HttpHeaders.CONTENT_TYPE, "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            applyCookiesAndHeaders(b, headers);
            return sendAndCaptureCookies(b.build());
        }

        String cookieHeader() {
            var sb = new StringBuilder();
            for (var e : cookies.entrySet()) {
                if (!sb.isEmpty()) sb.append("; ");
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }

        private void applyCookiesAndHeaders(HttpRequest.Builder builder, Map<String, String> extraHeaders) {
            String cookieVal = cookieHeader();
            if (!cookieVal.isEmpty()) {
                builder.header(HttpHeaders.COOKIE, cookieVal);
            }
            for (var e : extraHeaders.entrySet()) {
                builder.header(e.getKey(), e.getValue());
            }
        }

        private HttpResponse<String> sendAndCaptureCookies(HttpRequest req) throws Exception {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                int semi = setCookie.indexOf(';');
                String pair = semi >= 0 ? setCookie.substring(0, semi) : setCookie;
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
            return resp;
        }

        private static String enc(String v) {
            return URLEncoder.encode(v, StandardCharsets.UTF_8);
        }
    }

    /**
     * Test-only controller enabled strictly when {@code ichat.test.mt-probe=true} so it has zero
     * footprint in existing tests or production contexts. Bootstraps realistic OIDC session
     * authentications carrying 0, 1, or N Keycloak organization memberships and lets refresh tests
     * deterministically mark a session due for back-channel refresh without flaky sleeps.
     */
    @Controller("/api/test-mt")
    @Requires(property = "ichat.test.mt-probe", value = "true")
    public static class TestMultiTenantProbeController {

        @Get("/session-login")
        @Secured(SecurityRule.IS_ANONYMOUS)
        public ProbeAck sessionLogin(Session session,
                                     @QueryValue String sub,
                                     @QueryValue String username,
                                     @QueryValue(defaultValue = "") String displayName,
                                     @QueryValue(defaultValue = "") String orgs,
                                     @Nullable @QueryValue String refreshToken,
                                     @Nullable @QueryValue Long lastRefreshAt) {
            var memberships = new ArrayList<KeycloakOrgMembership>();
            var rawOrgClaim = new LinkedHashMap<String, Object>();
            if (orgs != null && !orgs.isBlank()) {
                for (String token : orgs.split(",")) {
                    String trimmed = token.trim();
                    if (trimmed.isEmpty()) continue;
                    String[] parts = trimmed.split(":");
                    String orgId = parts[0];
                    String slug = parts[1];
                    boolean isAdmin = parts.length > 2 && "admin".equalsIgnoreCase(parts[2]);
                    List<String> groups = isAdmin
                            ? List.of(KeycloakOrgClaimsParser.DEFAULT_ADMIN_GROUP)
                            : List.of("/members");
                    memberships.add(new KeycloakOrgMembership(orgId, slug, groups));
                    rawOrgClaim.put(slug, Map.of("id", orgId, "groups", groups));
                }
            }
            var attrs = new HashMap<String, Object>();
            attrs.put("sub", sub);
            attrs.put("preferred_username", username);
            attrs.put("email", username + "@example.test");
            attrs.put("email_verified", Boolean.TRUE);
            attrs.put("name", displayName.isBlank() ? username : displayName);
            attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_ORGANIZATIONS, List.copyOf(memberships));
            if (!rawOrgClaim.isEmpty()) {
                attrs.put(KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, rawOrgClaim);
            }
            if (refreshToken != null && !refreshToken.isBlank()) {
                attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN, refreshToken);
            }
            attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT,
                    lastRefreshAt != null ? lastRefreshAt : System.currentTimeMillis());

            var auth = Authentication.build(username, List.of(KeycloakRolesFinder.ROLE_USER), attrs);
            session.put(SecurityFilter.AUTHENTICATION, auth);
            return new ProbeAck(true, username, memberships.size());
        }

        @Get("/force-refresh-due")
        @Secured(SecurityRule.IS_AUTHENTICATED)
        public ProbeAck forceRefreshDue(Session session) {
            var current = session.get(SecurityFilter.AUTHENTICATION, Authentication.class).orElseThrow();
            var attrs = new HashMap<String, Object>(current.getAttributes());
            attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT, 0L);
            session.put(SecurityFilter.AUTHENTICATION,
                    Authentication.build(current.getName(), current.getRoles(), attrs));
            return new ProbeAck(true, current.getName(), 0);
        }

        @Serdeable
        public record ProbeAck(boolean ok, String username, int orgCount) {}
    }

    /**
     * Shared JDK {@link WebSocket.Listener} recorder for multi-tenant WS tests with both
     * positive-match helpers and single-window non-vacuous negative leak assertions.
     */
    static final class RecordingWs implements WebSocket.Listener {
        private final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        private final CountDownLatch closed = new CountDownLatch(1);
        private final AtomicInteger closeCode = new AtomicInteger(-1);

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                frames.offer(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeCode.set(statusCode);
            closed.countDown();
            return null;
        }

        String awaitContaining(String needle) throws InterruptedException {
            String found = awaitContainingOrNull(needle, 5000);
            assertThat(found).as("Timed out waiting for WS frame containing: %s", needle).isNotNull();
            return found;
        }

        @Nullable String awaitContainingOrNull(String needle, long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                String frame = frames.poll(remMs, TimeUnit.MILLISECONDS);
                if (frame != null && frame.contains(needle)) {
                    return frame;
                }
            }
            return null;
        }

        /**
         * Collects every frame arriving during {@code windowMs} in a single pass and asserts that
         * none contains any of {@code forbiddenNeedles} (avoiding destructive multi-call polling).
         */
        void assertNoFrameContaining(long windowMs, String... forbiddenNeedles) throws InterruptedException {
            List<String> collected = collectForMillis(windowMs);
            for (String frame : collected) {
                for (String needle : forbiddenNeedles) {
                    assertThat(frame)
                            .as("Unexpected leaked WS frame containing '%s': %s", needle, frame)
                            .doesNotContain(needle);
                }
            }
        }

        List<String> collectForMillis(long windowMs) throws InterruptedException {
            var collected = new ArrayList<String>();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMs);
            while (System.nanoTime() < deadline) {
                long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                String frame = frames.poll(remMs, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    collected.add(frame);
                }
            }
            frames.drainTo(collected);
            return collected;
        }

        void drainMillis(long ms) throws InterruptedException {
            collectForMillis(ms);
        }

        int awaitCloseCode(long seconds) throws InterruptedException {
            assertThat(closed.await(seconds, TimeUnit.SECONDS)).isTrue();
            return closeCode.get();
        }
    }
}
