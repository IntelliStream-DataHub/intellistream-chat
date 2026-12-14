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

package ai.intellistream.chat.integration;

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.ApiKeyAuthenticationFetcher;
import ai.intellistream.chat.security.CsrfProtectionFilter;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityBoundaryIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:18-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static {
        POSTGRES.start();
    }

    @Override
    public Map<String, String> getProperties() {
        return Map.of(
                "datasources.default.url", POSTGRES.getJdbcUrl(),
                "datasources.default.username", POSTGRES.getUsername(),
                "datasources.default.password", POSTGRES.getPassword(),
                "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"
        );
    }

    @Inject @Client("/") HttpClient client;
    @Inject UserRepository users;
    @Inject UserService userService;
    @Inject ApiKeyService apiKeys;
    @Inject SuspensionRegistry suspensions;

    @AfterEach
    void tearDown() {
        suspensions.clear();
    }

    @Test
    void apiKeysAuthenticateWithoutAdminPrivilegesEnforceSuspensionCsrfAndTwoTierRateLimits() {
        // Anonymous /api/session succeeds and issues SameSite=Strict XSRF-TOKEN cookie
        var sessResp = client.toBlocking().exchange(HttpRequest.GET("/api/session"), String.class);
        assertThat(sessResp.code()).isEqualTo(HttpStatus.OK.getCode());
        assertThat(sessResp.body()).contains("\"authenticated\":false");
        assertThat(sessResp.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .anyMatch(c -> c.startsWith("XSRF-TOKEN=") && c.contains("SameSite=Strict"));

        // Unauthenticated /api/me is refused with 401
        assertThatThrownBy(() -> client.toBlocking().exchange(HttpRequest.GET("/api/me"), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(401));

        // Create an admin user and mint a personal API key — API key MUST NOT grant ROLE_ADMIN.
        var admin = users.save(User.createNew("sub-sec-admin", "secadmin", "secadmin@example.test", true, "Sec Admin", true));
        var created = apiKeys.create(admin.id(), "automation", 7);

        var meResp = client.toBlocking().exchange(
                HttpRequest.GET("/api/me").bearerAuth(created.rawToken()), String.class);
        assertThat(meResp.code()).isEqualTo(HttpStatus.OK.getCode());
        assertThat(meResp.body())
                .contains("\"username\":\"secadmin\"")
                .contains("\"workspaceAdmin\":false")
                .doesNotContain("ROLE_ADMIN");

        // Stateless Bearer POST bypasses cookie CSRF check and succeeds
        var pingResp = client.toBlocking().exchange(
                HttpRequest.POST("/api/test-csrf/authed", "").bearerAuth(created.rawToken()), String.class);
        assertThat(pingResp.code()).isEqualTo(HttpStatus.OK.getCode());

        // Non-Bearer POST without CSRF header or with mismatched token is rejected with 403
        assertThatThrownBy(() -> client.toBlocking().exchange(HttpRequest.POST("/api/test-csrf/open", ""), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(403));

        // Dummy Authorization: Bearer garbage must NOT bypass CSRF protection
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.POST("/api/test-csrf/open", "").bearerAuth("garbage"), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(403));

        // Mismatched CSRF token is rejected with 403
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.POST("/api/test-csrf/open", "")
                        .cookie(Cookie.of(CsrfProtectionFilter.COOKIE_NAME, "tok-a"))
                        .header(CsrfProtectionFilter.HEADER_NAME, "tok-b"),
                String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(403));

        // Matching CSRF cookie + header passes
        var csrfOk = client.toBlocking().exchange(
                HttpRequest.POST("/api/test-csrf/open", "")
                        .cookie(Cookie.of(CsrfProtectionFilter.COOKIE_NAME, "valid-csrf-token"))
                        .header(CsrfProtectionFilter.HEADER_NAME, "valid-csrf-token"),
                String.class);
        assertThat(csrfOk.code()).isEqualTo(HttpStatus.OK.getCode());

        // Exhausting 30 bogus attempts on ONE prefix from a NAT IP returns 429 on attempt 31...
        String badKey = "ichat_BADPREFIX1" + "a".repeat(33);
        for (int i = 0; i < ApiKeyAuthenticationFetcher.MAX_INVALID_PER_PREFIX_PER_MIN; i++) {
            assertThatThrownBy(() -> client.toBlocking().exchange(
                    HttpRequest.GET("/api/me")
                            .header("X-Forwarded-For", "198.51.100.77")
                            .bearerAuth(badKey), String.class))
                    .isInstanceOf(HttpClientResponseException.class)
                    .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(401));
        }
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me")
                        .header("X-Forwarded-For", "198.51.100.77")
                        .bearerAuth(badKey), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(429));

        // ...while a VALID key with a different prefix from the SAME NAT IP still succeeds!
        var stillValid = client.toBlocking().exchange(
                HttpRequest.GET("/api/me")
                        .header("X-Forwarded-For", "198.51.100.77")
                        .bearerAuth(created.rawToken()), String.class);
        assertThat(stillValid.code()).isEqualTo(HttpStatus.OK.getCode());

        // Per-IP 120/min tier across distinct well-formed prefixes from one IP returns 429 on attempt 121
        for (int i = 0; i < ApiKeyAuthenticationFetcher.MAX_INVALID_PER_IP_PER_MIN; i++) {
            String distinctPrefixKey = String.format("ichat_IP%04d", i) + "b".repeat(37);
            assertThatThrownBy(() -> client.toBlocking().exchange(
                    HttpRequest.GET("/api/me")
                            .header("X-Forwarded-For", "198.51.100.88")
                            .bearerAuth(distinctPrefixKey), String.class))
                    .isInstanceOf(HttpClientResponseException.class)
                    .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(401));
        }
        String overflowKey = "ichat_IP9999" + "b".repeat(37);
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me")
                        .header("X-Forwarded-For", "198.51.100.88")
                        .bearerAuth(overflowKey), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(429));

        // Suspending the user in Postgres ONLY (without populating SuspensionRegistry) still blocks
        // their active API key with 403 via ApiKeyService.VerifyResult.Suspended
        users.updateSuspension(admin.id(), java.time.Instant.now(), "policy", admin.id());
        assertThat(suspensions.isSuspended(admin.id())).isFalse();
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me").bearerAuth(created.rawToken()), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(403));

        // seedFromDatabase loads the DB suspension and prunes it again once unsuspended
        suspensions.seedFromDatabase();
        assertThat(suspensions.isSuspended(admin.id())).isTrue();
        users.updateSuspension(admin.id(), null, null, null);
        suspensions.seedFromDatabase();
        assertThat(suspensions.isSuspended(admin.id())).isFalse();

        // Suspending via in-memory registry also immediately blocks their active API key with 403
        suspensions.suspend(admin);
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me").bearerAuth(created.rawToken()), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(403));
        suspensions.unsuspend(admin);

        // Revoking the key immediately yields 401
        apiKeys.revoke(admin.id(), created.key().id());
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me").bearerAuth(created.rawToken()), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(401));
    }

    @Test
    void userServiceSanitizesHandlesSuffixesCollisionsHandlesConcurrentFirstLoginsAndRelinksVerifiedEmail()
            throws Exception {
        // Email-shaped preferred_username strips @domain; hostile characters fall back to user-<subPrefix>
        var emailUser = userService.upsert(new UserService.ClaimView(
                "sub-email-1", "olav@example.test", "olav@example.test", true, "Olav", false));
        assertThat(emailUser.username()).isEqualTo("olav");

        var hostile = userService.upsert(new UserService.ClaimView(
                "sub-hostile-99", "bad user <script>", "hostile@example.test", false, "Hostile", false));
        assertThat(hostile.username()).isEqualTo("user-subhostile99");

        // Case-insensitive collision suffixing: second distinct subject wanting "OLAV" gets suffixed
        var collision = userService.upsert(new UserService.ClaimView(
                "sub-col2", "OLAV", "olav2@example.test", false, "Olav 2", false));
        assertThat(collision.username()).isEqualTo("OLAV-subcol");
        // Re-upserting the suffixed user keeps their suffixed handle instead of violating uk_users_username_lower
        var collisionAgain = userService.upsert(new UserService.ClaimView(
                "sub-col2", "OLAV", "olav2@example.test", false, "Olav Two", false));
        assertThat(collisionAgain.id()).isEqualTo(collision.id());
        assertThat(collisionAgain.username()).isEqualTo("OLAV-subcol");

        // Concurrent first-time logins for the same brand-new subject all succeed cleanly on the same row
        int threads = 8;
        var barrier = new CyclicBarrier(threads);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Long>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return userService.upsert(new UserService.ClaimView(
                            "sub-race-first", "raceuser", "race@example.test", true, "Race User", false)).id();
                }));
            }
            Long firstId = futures.getFirst().get();
            for (var f : futures) {
                assertThat(f.get()).isEqualTo(firstId);
            }

            // Concurrent distinct subjects racing for the exact same free desired handle must ALL
            // succeed cleanly without duplicate-key 500s, producing distinct handles.
            int distinctCount = 4;
            var distinctBarrier = new CyclicBarrier(distinctCount);
            List<Future<User>> distinctFutures = new ArrayList<>();
            for (int i = 0; i < distinctCount; i++) {
                final int idx = i;
                distinctFutures.add(pool.submit(() -> {
                    distinctBarrier.await();
                    return userService.upsert(new UserService.ClaimView(
                            "sub-distinct-race-" + idx, "racedhandle",
                            "raced" + idx + "@example.test", false, "Raced " + idx, false));
                }));
            }
            List<User> distinctUsers = new ArrayList<>();
            for (var f : distinctFutures) {
                distinctUsers.add(f.get());
            }
            assertThat(distinctUsers.stream().map(User::id).distinct().count()).isEqualTo(distinctCount);
            assertThat(distinctUsers.stream().map(u -> u.username().toLowerCase()).distinct().count())
                    .isEqualTo(distinctCount);
            assertThat(distinctUsers.stream().map(User::username)).contains("racedhandle");
        } finally {
            pool.shutdownNow();
        }

        // Fast path + admin revocation miss
        assertThat(userService.findUnchanged(new UserService.ClaimView(
                "sub-email-1", "olav", "olav@example.test", true, "Olav", false))).isPresent();
        assertThat(userService.findUnchanged(new UserService.ClaimView(
                "sub-email-1", "olav", "olav@example.test", true, "Olav", true))).isEmpty();

        // Unverified email with new subject must NOT hijack the existing account
        var unverified = userService.upsert(new UserService.ClaimView(
                "new-unverified-sub", "otheruser", "olav@example.test", false, "Other", false));
        assertThat(unverified.id()).isNotEqualTo(emailUser.id());

        // Single account with verified email DOES relink when a new subject arrives
        var solo = userService.upsert(new UserService.ClaimView(
                "solo-old-sub", "solouser", "solo@example.test", true, "Solo", false));
        var relinked = userService.upsert(new UserService.ClaimView(
                "solo-new-sub", "solouser", "solo@example.test", true, "Solo", false));
        assertThat(relinked.id()).isEqualTo(solo.id());
        assertThat(relinked.subject()).isEqualTo("solo-new-sub");
    }
}
