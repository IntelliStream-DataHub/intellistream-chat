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

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.SuspensionEnforcementFilter;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.simple.SimpleHttpRequest;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.security.token.Claims;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CsrfAndApiKeyFetcherTest {

    @Test
    void bearerHeaderWithOidcSessionAuthenticationCarryingAzpIsRejectedWith401NotExemptFromCsrf() {
        var filter = new CsrfProtectionFilter();
        Authentication oidcSessionAuth = Authentication.build(
                "alice",
                List.of("ROLE_USER"),
                Map.of("sub", "sub-alice", "azp", "ichat-client", "aud", "ichat-client"));

        // Unsafe POST with dummy Bearer header + OIDC session auth carrying azp/aud MUST get 401
        MutableHttpRequest<?> postReq = HttpRequest.POST("/api/channels", "{}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer garbage-token");
        postReq.setAttribute(SecurityFilter.AUTHENTICATION, oidcSessionAuth);

        var postResp = filter.enforceCsrf(postReq);
        assertThat(postResp).isNotNull();
        assertThat(postResp.code()).isEqualTo(HttpStatus.UNAUTHORIZED.getCode());

        // Safe GET with dummy Bearer header + OIDC session auth MUST also get 401 (no silent session fallback)
        MutableHttpRequest<?> getReq = HttpRequest.GET("/api/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer garbage-token");
        getReq.setAttribute(SecurityFilter.AUTHENTICATION, oidcSessionAuth);

        var getResp = filter.enforceCsrf(getReq);
        assertThat(getResp).isNotNull();
        assertThat(getResp.code()).isEqualTo(HttpStatus.UNAUTHORIZED.getCode());
    }

    @Test
    void apiKeyAndBearerJwtAuthenticationAreExemptFromCsrfWhilePartialJwtValidationIsNot() {
        var filter = new CsrfProtectionFilter();

        MutableHttpRequest<?> apiKeyReq = HttpRequest.POST("/api/channels", "{}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer ichat_valid");
        apiKeyReq.setAttribute(SecurityFilter.AUTHENTICATION,
                new ApiKeyAuthentication(Tenant.DEFAULT_TENANT_ID, Tenant.DEFAULT_SLUG, 1L, "alice", "sub-alice"));
        assertThat(filter.enforceCsrf(apiKeyReq)).isNull();

        // Client validator passing alone (before a later validator like exp rejects the JWT) must
        // NEVER mark a session fallback as stateless Bearer auth.
        var validator = new BearerJwtClientValidator("ichat-client");
        MutableHttpRequest<?> expiredJwtWithSession = HttpRequest.POST("/api/channels", "{}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer eyJhbGciOiJSUzI1NiJ9.expired.sig");
        Claims claims = mock(Claims.class);
        when(claims.get("iss")).thenReturn("http://localhost:8081/realms/ichat-realm");
        when(claims.get("sub")).thenReturn("sub-alice");
        when(claims.get("azp")).thenReturn("ichat-client");
        assertThat(validator.validate(claims, expiredJwtWithSession)).isTrue();
        // Later validator rejected the JWT, so SessionAuthenticationFetcher supplied session auth:
        expiredJwtWithSession.setAttribute(SecurityFilter.AUTHENTICATION,
                Authentication.build("alice", List.of("ROLE_USER"), Map.of("azp", "ichat-client")));
        var rejected = filter.enforceCsrf(expiredJwtWithSession);
        assertThat(rejected).isNotNull();
        assertThat(rejected.code()).isEqualTo(HttpStatus.UNAUTHORIZED.getCode());

        // Only a fully validated BearerJwtAuthentication (produced by BearerJwtAuthenticationFactory)
        // is exempted from CSRF.
        MutableHttpRequest<?> validJwtReq = HttpRequest.POST("/api/channels", "{}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer eyJhbGciOiJSUzI1NiJ9.valid.sig");
        validJwtReq.setAttribute(SecurityFilter.AUTHENTICATION,
                new BearerJwtAuthentication(Authentication.build("alice", List.of("ROLE_USER"))));
        assertThat(filter.enforceCsrf(validJwtReq)).isNull();
    }

    @Test
    void suspensionFilterRunsExplicitlyBeforeCsrfFilterAndCurrentUserThrowsUnauthenticatedOnNull() {
        var suspensionFilter = new SuspensionEnforcementFilter(mock(SuspensionRegistry.class));
        var csrfFilter = new CsrfProtectionFilter();
        assertThat(suspensionFilter.getOrder()).isLessThan(csrfFilter.getOrder());

        var currentUser = new CurrentUser(mock(UserService.class), mock(UserRepository.class), new KeycloakOrgClaimsParser());
        var defaultTenant = new TenantContext(
                Tenant.DEFAULT_TENANT_ID, Tenant.DEFAULT_SLUG, Tenant.DEFAULT_KEYCLOAK_ORG_ID,
                "Default Workspace", false, List.of());
        assertThatThrownBy(() -> currentUser.resolve(null, defaultTenant))
                .isInstanceOf(UnauthenticatedException.class);
        assertThatThrownBy(() -> currentUser.resolve(
                Authentication.build("alice", List.of("ROLE_USER")), null))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void resolveClientIpAcceptsOnlyIpLiteralsAndNeverResolvesHostnames() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        InetAddress publicPeer = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 9});

        // Trusted proxy + IPv4 literal
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(loopback, "198.51.100.42"))).isEqualTo("198.51.100.42");

        // Trusted proxy + bracketed IPv6 literal
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(loopback, "[2001:db8::1]"))).isEqualTo("2001:db8:0:0:0:0:0:1");

        // Trusted proxy + hostname in XFF -> falls back immediately without DNS
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(loopback, "attacker.invalid"))).isEqualTo("127.0.0.1");
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(loopback, "198.51.100.42, evil.invalid"))).isEqualTo("127.0.0.1");

        // Trusted proxy + malformed / zone-id XFF -> falls back
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(loopback, "fe80::1%eth0"))).isEqualTo("127.0.0.1");
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(loopback, "not-an-ip"))).isEqualTo("127.0.0.1");

        // Public peer cannot spoof XFF
        assertThat(ApiKeyAuthenticationFetcher.resolveClientIp(
                requestWithPeer(publicPeer, "198.51.100.42"))).isEqualTo("203.0.113.9");
    }

    @Test
    void concurrencyCapRejectsExcessInFlightApiKeyLookupsWithoutStarvingDbPool() throws Exception {
        ApiKeyService apiKeys = mock(ApiKeyService.class);
        when(apiKeys.isEnabled()).thenReturn(true);

        CountDownLatch twoInFlight = new CountDownLatch(2);
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        AtomicInteger verifyCalls = new AtomicInteger();
        var base = User.createNew(Tenant.DEFAULT_TENANT_ID, "sub-1", "alice", "alice@example.test", true, "Alice", false);
        var owner = new User(1L, Tenant.DEFAULT_TENANT_ID, base.subject(), base.username(), base.email(), base.emailVerified(),
                base.displayName(), base.createdAt(), base.theme(), base.tutorialDismissed(),
                base.zoneId(), base.oidcZoneId(), base.detectedZoneId(), base.hourCycle(), base.dateStyle(),
                base.zonePromptDismissed(), base.notifyDefault(), base.notifyDmDefault(),
                base.emailNotifyEnabled(), base.emailNotifyDelayMinutes(), base.emailNotifyRepeatMinutes(),
                base.avatarStorageKey(), base.avatarContentType(), base.avatarUpdatedAt(),
                base.lastActiveAt(), base.admin(), base.suspendedAt(), base.suspendedBy(), base.suspensionNote());
        var tenant = new Tenant(Tenant.DEFAULT_TENANT_ID, Tenant.DEFAULT_KEYCLOAK_ORG_ID, Tenant.DEFAULT_SLUG,
                "Default Workspace", null, true, base.createdAt(), base.createdAt());
        when(apiKeys.verify(anyString())).thenAnswer(inv -> {
            verifyCalls.incrementAndGet();
            twoInFlight.countDown();
            releaseWorkers.await(5, TimeUnit.SECONDS);
            return new ApiKeyService.VerifyResult.Valid(null, owner, tenant);
        });

        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var fetcher = new ApiKeyAuthenticationFetcher(apiKeys, new RateLimiter(true), pool, 2, 100L);
            String token = "ichat_CONCAPTEST" + "a".repeat(33);
            var req = HttpRequest.GET("/api/me").bearerAuth(token);

            CountDownLatch firstTwoDone = new CountDownLatch(2);
            subscribeAsync(fetcher.fetchAuthentication(req), firstTwoDone);
            subscribeAsync(fetcher.fetchAuthentication(req), firstTwoDone);

            assertThat(twoInFlight.await(5, TimeUnit.SECONDS)).isTrue();

            // Sustained overload: 3rd concurrent request times out waiting for a permit (100ms) -> 429 without hitting DB
            AtomicReference<Throwable> thirdErr = new AtomicReference<>();
            CountDownLatch thirdDone = new CountDownLatch(1);
            fetcher.fetchAuthentication(req).subscribe(new Subscriber<>() {
                @Override public void onSubscribe(Subscription s) { s.request(1); }
                @Override public void onNext(Authentication auth) {}
                @Override public void onError(Throwable t) { thirdErr.set(t); thirdDone.countDown(); }
                @Override public void onComplete() { thirdDone.countDown(); }
            });
            assertThat(thirdDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(thirdErr.get()).isInstanceOf(RateLimitExceededException.class);
            assertThat(verifyCalls.get()).isEqualTo(2);

            // Release the 2 in-flight calls and verify a burst of 4 concurrent requests on a 2-permit
            // fetcher with a 2s wait timeout ALL queue smoothly and succeed instead of returning 429.
            releaseWorkers.countDown();
            assertThat(firstTwoDone.await(5, TimeUnit.SECONDS)).isTrue();

            CountDownLatch burstStarted = new CountDownLatch(2);
            CountDownLatch burstRelease = new CountDownLatch(1);
            when(apiKeys.verify(anyString())).thenAnswer(inv -> {
                burstStarted.countDown();
                burstRelease.await(5, TimeUnit.SECONDS);
                return new ApiKeyService.VerifyResult.Valid(null, owner, tenant);
            });
            var queuingFetcher = new ApiKeyAuthenticationFetcher(apiKeys, new RateLimiter(true), pool, 2, 2000L);
            AtomicInteger burstSuccesses = new AtomicInteger();
            CountDownLatch burstDone = new CountDownLatch(4);
            for (int i = 0; i < 4; i++) {
                queuingFetcher.fetchAuthentication(req).subscribe(new Subscriber<>() {
                    @Override public void onSubscribe(Subscription s) { s.request(1); }
                    @Override public void onNext(Authentication auth) {
                        if (auth instanceof ApiKeyAuthentication) burstSuccesses.incrementAndGet();
                    }
                    @Override public void onError(Throwable t) { burstDone.countDown(); }
                    @Override public void onComplete() { burstDone.countDown(); }
                });
            }
            assertThat(burstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            burstRelease.countDown();
            assertThat(burstDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(burstSuccesses.get()).isEqualTo(4);
        } finally {
            releaseWorkers.countDown();
            pool.shutdownNow();
        }
    }

    private static void subscribeAsync(org.reactivestreams.Publisher<Authentication> pub, CountDownLatch done) {
        pub.subscribe(new Subscriber<>() {
            @Override public void onSubscribe(Subscription s) { s.request(1); }
            @Override public void onNext(Authentication auth) {}
            @Override public void onError(Throwable t) { done.countDown(); }
            @Override public void onComplete() { done.countDown(); }
        });
    }

    private static HttpRequest<?> requestWithPeer(InetAddress peer, String xff) {
        var req = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/api/me", null) {
            @Override
            public InetSocketAddress getRemoteAddress() {
                return new InetSocketAddress(peer, 54321);
            }
        };
        if (xff != null) {
            req.header("X-Forwarded-For", xff);
        }
        return req;
    }
}
