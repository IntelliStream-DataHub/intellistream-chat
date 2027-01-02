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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.PresenceKind;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.MessageMentionRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.ApiKeyAuthenticationFetcher;
import ai.intellistream.chat.security.BearerJwtAuthenticationFactory;
import ai.intellistream.chat.security.CsrfProtectionFilter;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.KeycloakOpenIdAuthenticationMapper;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.KeycloakRolesFinder;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.UnauthenticatedException;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.PresenceService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.json.JsonMapper;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.oauth2.endpoint.token.response.OpenIdAuthenticationMapper;
import io.micronaut.security.oauth2.endpoint.token.response.OpenIdClaims;
import io.micronaut.security.oauth2.endpoint.token.response.OpenIdTokenResponse;
import io.micronaut.security.token.jwt.validator.JwtAuthenticationFactory;
import io.micronaut.transaction.SynchronousTransactionManager;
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
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:19-alpine")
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
                "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm",
                "micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret"
        );
    }

    @Inject io.micronaut.runtime.server.EmbeddedServer server;
    @Inject @Client("/") HttpClient client;
    @Inject UserRepository users;
    @Inject UserService userService;
    @Inject ApiKeyService apiKeys;
    @Inject SuspensionRegistry suspensions;
    @Inject JwtAuthenticationFactory jwtAuthenticationFactory;
    @Inject OpenIdAuthenticationMapper openIdAuthenticationMapper;
    @Inject AppSettingsService appSettings;
    @Inject PresenceService presenceService;
    @Inject MentionService mentionService;
    @Inject ChannelRepository channels;
    @Inject ChannelMemberRepository channelMembers;
    @Inject MessageRepository messages;
    @Inject MessageMentionRepository messageMentions;
    @Inject SynchronousTransactionManager<java.sql.Connection> txManager;
    @Inject JsonMapper jsonMapper;

    @AfterEach
    void tearDown() {
        suspensions.clear();
    }

    @Test
    void apiKeysAuthenticateWithoutAdminPrivilegesEnforceSuspensionCsrfAndTwoTierRateLimits() throws Exception {
        // Verify @Replaces(DefaultJwtAuthenticationFactory) and @Replaces(DefaultOpenIdAuthenticationMapper) are active
        assertThat(jwtAuthenticationFactory).isInstanceOf(BearerJwtAuthenticationFactory.class);
        assertThat(openIdAuthenticationMapper).isInstanceOf(KeycloakOpenIdAuthenticationMapper.class);

        long t = Tenant.DEFAULT_TENANT_ID;
        var adminTenant = new TenantContext(
                t, Tenant.DEFAULT_SLUG, Tenant.DEFAULT_KEYCLOAK_ORG_ID, "Default Workspace", true, List.of());
        var memberTenant = new TenantContext(
                t, Tenant.DEFAULT_SLUG, Tenant.DEFAULT_KEYCLOAK_ORG_ID, "Default Workspace", false, List.of());

        // Verify KeycloakOpenIdAuthenticationMapper parses organization claims without granting global ROLE_ADMIN,
        // preserves `sub`, and derives workspace-admin strictly from TenantContext.tenantAdmin()
        OpenIdClaims mockClaims = org.mockito.Mockito.mock(OpenIdClaims.class);
        org.mockito.Mockito.when(mockClaims.getSubject()).thenReturn("oidc-sub-admin-1");
        org.mockito.Mockito.when(mockClaims.getClaims()).thenReturn(Map.of(
                "sub", "oidc-sub-admin-1",
                "preferred_username", "oidcadm",
                "email", "oidcadm@example.test",
                "email_verified", true,
                "realm_access", Map.of("roles", List.of("ichat-admin")),
                KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, Map.of(
                        Tenant.DEFAULT_SLUG, Map.of(
                                "id", Tenant.DEFAULT_KEYCLOAK_ORG_ID,
                                "groups", List.of(KeycloakOrgClaimsParser.DEFAULT_ADMIN_GROUP)))));
        var tokenResponse = new OpenIdTokenResponse();
        tokenResponse.setIdToken("mock-id-token-xyz");
        var oidcFuture = new java.util.concurrent.CompletableFuture<io.micronaut.security.authentication.AuthenticationResponse>();
        openIdAuthenticationMapper.createAuthenticationResponse(
                "keycloak", tokenResponse, mockClaims, null)
                .subscribe(new org.reactivestreams.Subscriber<>() {
                    @Override public void onSubscribe(org.reactivestreams.Subscription s) { s.request(1); }
                    @Override public void onNext(io.micronaut.security.authentication.AuthenticationResponse r) { oidcFuture.complete(r); }
                    @Override public void onError(Throwable t) { oidcFuture.completeExceptionally(t); }
                    @Override public void onComplete() {}
                });
        var oidcResp = oidcFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(oidcResp).isNotNull();
        assertThat(oidcResp.isAuthenticated()).isTrue();
        var mappedAuth = oidcResp.getAuthentication().orElseThrow();
        assertThat(mappedAuth.getRoles())
                .contains(KeycloakRolesFinder.ROLE_USER)
                .doesNotContain(KeycloakRolesFinder.ROLE_ADMIN);
        assertThat(mappedAuth.getAttributes().get("sub")).isEqualTo("oidc-sub-admin-1");
        assertThat(mappedAuth.getAttributes().get("openIdToken")).isEqualTo("mock-id-token-xyz");
        var parsedOrgs = KeycloakOpenIdAuthenticationMapper.organizationsOf(mappedAuth, new KeycloakOrgClaimsParser());
        assertThat(parsedOrgs).singleElement().satisfies(org -> {
            assertThat(org.keycloakOrgId()).isEqualTo(Tenant.DEFAULT_KEYCLOAK_ORG_ID);
            assertThat(org.isAdmin(KeycloakOrgClaimsParser.DEFAULT_ADMIN_GROUP)).isTrue();
        });
        assertThat(CurrentUser.isWorkspaceAdmin(mappedAuth, adminTenant)).isTrue();
        assertThat(CurrentUser.isWorkspaceAdmin(mappedAuth, memberTenant)).isFalse();

        // CurrentUser.claimsOf fails closed when immutable `sub` claim is missing
        assertThatThrownBy(() -> CurrentUser.claimsOf(Authentication.build("alice", List.of("ROLE_USER")), memberTenant))
                .isInstanceOf(UnauthenticatedException.class);

        // Login redirect points to Micronaut OAuth2 Keycloak login endpoint without hitting Keycloak
        var noRedirectClient = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
        var loginResp = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/login")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(loginResp.statusCode()).isEqualTo(303);
        assertThat(loginResp.headers().firstValue("Location")).contains("/oauth2/authorization/keycloak");

        // Following /oauth2/authorization/keycloak redirects to Keycloak's authorization URL (zero startup discovery)
        var oauthResp = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/oauth2/authorization/keycloak")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(oauthResp.statusCode()).isIn(302, 303);
        assertThat(oauthResp.headers().firstValue("Location").orElse(""))
                .startsWith("http://localhost:8081/realms/ichat-realm/protocol/openid-connect/auth");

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
        var admin = users.save(User.createNew(t, "sub-sec-admin", "secadmin", "secadmin@example.test", true, "Sec Admin", true));
        var created = apiKeys.create(admin, "automation", 7);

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

        // HTML form POST carrying _csrf form parameter matching XSRF-TOKEN cookie also passes (e.g. POST /logout)
        var formCsrfOk = client.toBlocking().exchange(
                HttpRequest.POST("/api/test-csrf/form", Map.of("_csrf", "form-csrf-token-16"))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED_TYPE)
                        .cookie(Cookie.of(CsrfProtectionFilter.COOKIE_NAME, "form-csrf-token-16")),
                String.class);
        assertThat(formCsrfOk.code()).isEqualTo(HttpStatus.OK.getCode());

        // Missing, mismatched, malformed percent-encoded, and >64 KiB form CSRF POSTs all return 403
        for (String badFormBody : List.of("other=1", "_csrf=wrong-tok", "_csrf=%ZZbad",
                "_csrf=form-csrf-token-16&pad=" + "x".repeat(70_000))) {
            assertThatThrownBy(() -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/test-csrf/form", badFormBody)
                            .contentType(MediaType.APPLICATION_FORM_URLENCODED_TYPE)
                            .cookie(Cookie.of(CsrfProtectionFilter.COOKIE_NAME, "form-csrf-token-16")),
                    String.class))
                    .isInstanceOf(HttpClientResponseException.class)
                    .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(403));
        }

        // Real startup fails fast via OidcClientSecretCheck when OIDC is enabled and client-secret is blank
        assertThatThrownBy(() -> {
            try (var ctx = io.micronaut.context.ApplicationContext.run(Map.of(
                    "datasources.default.url", POSTGRES.getJdbcUrl(),
                    "datasources.default.username", POSTGRES.getUsername(),
                    "datasources.default.password", POSTGRES.getPassword(),
                    "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm",
                    "micronaut.security.oauth2.enabled", "true",
                    "micronaut.security.oauth2.clients.keycloak.client-secret", "   "))) {
                ctx.getBean(ai.intellistream.chat.security.OidcClientSecretCheck.class);
            }
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KEYCLOAK_CLIENT_SECRET");

        // Chunked / unknown-length form POST (Transfer-Encoding: chunked) is rejected with 403 before buffering
        var chunkedFormResp = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/api/test-csrf/form"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Cookie", CsrfProtectionFilter.COOKIE_NAME + "=form-csrf-token-16")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofInputStream(
                                () -> new java.io.ByteArrayInputStream("_csrf=form-csrf-token-16".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(chunkedFormResp.statusCode()).isEqualTo(403);

        // Browser session login + CSRF-protected POST /logout clears session and sends id_token_hint
        var sessionLoginResp = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort()
                                + "/api/test-csrf/session-login?sub=sub-browser-logout&username=browserlogout&admin=true&idToken=mock-id-tok-99"))
                        .GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(sessionLoginResp.statusCode()).isEqualTo(200);
        String sessionCookie = sessionLoginResp.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("SESSION="))
                .map(c -> c.substring(0, c.indexOf(';')))
                .findFirst().orElseThrow();
        String xsrfCookieVal = sessionLoginResp.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("XSRF-TOKEN="))
                .map(c -> c.substring("XSRF-TOKEN=".length(), c.indexOf(';')))
                .findFirst().orElseThrow();
        String cookieHeader = sessionCookie + "; XSRF-TOKEN=" + xsrfCookieVal;

        // Browser session works on /api/me before logout
        var preLogoutMe = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/api/me"))
                        .header("Cookie", cookieHeader)
                        .GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(preLogoutMe.statusCode()).isEqualTo(200);
        assertThat(preLogoutMe.body()).contains("\"workspaceAdmin\":true");

        // Browser POST /logout WITHOUT _csrf returns 403
        var logoutNoCsrf = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/logout"))
                        .header("Cookie", cookieHeader)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(""))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(logoutNoCsrf.statusCode()).isEqualTo(403);

        // Browser POST /logout WITH matching _csrf form param redirects 303 with id_token_hint AND clears session
        var browserLogoutResp = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/logout"))
                        .header("Cookie", cookieHeader)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("_csrf=" + xsrfCookieVal))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(browserLogoutResp.statusCode()).isEqualTo(303);
        assertThat(browserLogoutResp.headers().allValues("Set-Cookie"))
                .anyMatch(c -> c.startsWith("SESSION=") && c.contains("Max-Age=0"));
        assertThat(browserLogoutResp.headers().firstValue("Location").orElse(""))
                .startsWith("http://localhost:8081/realms/ichat-realm/protocol/openid-connect/logout")
                .contains("client_id=ichat-client")
                .contains("id_token_hint=mock-id-tok-99")
                .contains("post_logout_redirect_uri=");

        // Reusing the same SESSION cookie after logout is rejected with 401
        var postLogoutMe = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/api/me"))
                        .header("Cookie", cookieHeader)
                        .GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(postLogoutMe.statusCode()).isEqualTo(401);

        // POST /logout with authenticated principal redirects (303) to Keycloak end-session endpoint
        var logoutResp = noRedirectClient.send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + server.getPort() + "/logout"))
                        .header("Authorization", "Bearer " + created.rawToken())
                        .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(logoutResp.statusCode()).isEqualTo(303);
        assertThat(logoutResp.headers().firstValue("Location").orElse(""))
                .startsWith("http://localhost:8081/realms/ichat-realm/protocol/openid-connect/logout")
                .contains("client_id=ichat-client")
                .contains("post_logout_redirect_uri=");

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

        // Suspending via in-memory registry also immediately blocks their active API key with 403,
        // sets Cache-Control: no-store, returns structured {code:"account_suspended"}, and still
        // allows /actuator/health (ALWAYS_ALLOWED list).
        suspensions.suspend(admin);
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me").bearerAuth(created.rawToken()), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> {
                    var resp = ((HttpClientResponseException) ex).getResponse();
                    assertThat(resp.code()).isEqualTo(403);
                    assertThat(resp.header(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
                    assertThat(resp.getBody(String.class).orElse("")).contains("\"code\":\"account_suspended\"");
                });
        var healthWhileSuspended = client.toBlocking().exchange(
                HttpRequest.GET("/actuator/health").bearerAuth(created.rawToken()), String.class);
        assertThat(healthWhileSuspended.code()).isEqualTo(200);

        // Non-API browser route returns HTML 403 with Cache-Control: no-store
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/test-page").bearerAuth(created.rawToken()), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> {
                    var resp = ((HttpClientResponseException) ex).getResponse();
                    assertThat(resp.code()).isEqualTo(403);
                    assertThat(resp.header(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
                    assertThat(resp.getContentType().map(MediaType::toString).orElse("")).contains("text/html");
                    assertThat(resp.getBody(String.class).orElse("")).contains("<h1>Account suspended</h1>");
                });
        suspensions.unsuspend(admin);

        // AppSettingsService + PresenceService wire contract + manual override while offline
        var updatedTitle = appSettings.updateTitle(t, "IntelliStream MN5");
        assertThat(appSettings.current(t).title()).isEqualTo("IntelliStream MN5");
        assertThat(updatedTitle.title()).isEqualTo("IntelliStream MN5");

        var statusDto = presenceService.setStatus(admin, "🚀", "Shipping MN5", null);
        assertThat(statusDto.statusEmoji()).isEqualTo("🚀");
        assertThat(statusDto.statusText()).isEqualTo("Shipping MN5");
        String statusJson = jsonMapper.writeValueAsString(statusDto);
        assertThat(statusJson).contains("\"statusEmoji\":\"🚀\"").contains("\"statusText\":\"Shipping MN5\"");

        // Manual override (DND / OFFLINE) wins even when disconnected, online == (kind == ACTIVE),
        // and no `manual` field is exposed on the wire so manual OFFLINE is indistinguishable from real offline.
        var dndDto = presenceService.setKind(admin, PresenceKind.DND);
        assertThat(dndDto.kind()).isEqualTo(PresenceKind.DND);
        assertThat(dndDto.online()).isFalse();
        assertThat(jsonMapper.writeValueAsString(dndDto)).doesNotContain("\"manual\"");

        // MentionService: private channel never leaks mentions to outsiders AND @channel excludes
        // both explicit channel NONE mutes AND untouched DEFAULT memberships whose account default is NONE
        var memberUser = users.save(User.createNew(t, "sub-m-member", "mmember", "mmember@example.test", true, "Member", false));
        var mutedUser = users.save(User.createNew(t, "sub-m-muted", "mmuted", "mmuted@example.test", true, "Muted", false));
        var defaultMutedBase = User.createNew(t, "sub-m-defmuted", "mdefmuted", "mdefmuted@example.test", true, "DefMuted", false);
        var defaultMutedUser = users.save(new User(null, t, defaultMutedBase.subject(), defaultMutedBase.username(),
                defaultMutedBase.email(), defaultMutedBase.emailVerified(), defaultMutedBase.displayName(),
                defaultMutedBase.createdAt(), defaultMutedBase.theme(), defaultMutedBase.tutorialDismissed(),
                defaultMutedBase.zoneId(), defaultMutedBase.oidcZoneId(), defaultMutedBase.detectedZoneId(),
                defaultMutedBase.hourCycle(), defaultMutedBase.dateStyle(), defaultMutedBase.zonePromptDismissed(),
                NotificationLevel.NONE, defaultMutedBase.notifyDmDefault(), defaultMutedBase.emailNotifyEnabled(),
                defaultMutedBase.emailNotifyDelayMinutes(), defaultMutedBase.emailNotifyRepeatMinutes(),
                null, null, null, null, false, null, null, null));
        var outsiderUser = users.save(User.createNew(t, "sub-m-out", "moutsider", "moutsider@example.test", true, "Outsider", false));
        var privChannel = channels.save(Channel.createNew(t, "priv-mentions", "priv-mentions", null, ChannelType.PRIVATE, admin.id()));
        channelMembers.save(ChannelMember.createNew(t, privChannel.id(), admin.id(), ChannelRole.ADMIN));
        channelMembers.save(ChannelMember.createNew(t, privChannel.id(), memberUser.id(), ChannelRole.MEMBER));
        channelMembers.save(ChannelMember.createNew(t, privChannel.id(), defaultMutedUser.id(), ChannelRole.MEMBER));
        channelMembers.save(new ChannelMember(null, t, privChannel.id(), mutedUser.id(), ChannelRole.MEMBER,
                java.time.Instant.now(), NotificationLevel.NONE, false, null, null, null, null, null));
        var msg = messages.save(Message.createNew(t, privChannel.id(), admin.id(),
                "Hey @mmember @moutsider @channel", null));
        java.util.Set<Long> mentionedIds = txManager.executeWrite(st ->
                mentionService.recordChannelMentions(msg.id(), privChannel, admin.id(), msg.bodyMarkdown()));
        assertThat(mentionedIds).containsExactly(memberUser.id());
        assertThat(messageMentions.findByMessageId(msg.id()).stream().map(m -> m.userId()).toList())
                .containsExactly(memberUser.id());

        // Revoking the key immediately yields 401
        apiKeys.revoke(t, admin.id(), created.key().id());
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/me").bearerAuth(created.rawToken()), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode()).isEqualTo(401));
    }

    @Test
    void userServiceSanitizesHandlesSuffixesCollisionsHandlesConcurrentFirstLoginsAndRelinksVerifiedEmail()
            throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        // Email-shaped preferred_username strips @domain; hostile characters fall back to user-<subPrefix>
        var emailUser = userService.upsert(t, new UserService.ClaimView(
                "sub-email-1", "olav@example.test", "olav@example.test", true, "Olav", false));
        assertThat(emailUser.username()).isEqualTo("olav");

        var hostile = userService.upsert(t, new UserService.ClaimView(
                "sub-hostile-99", "bad user <script>", "hostile@example.test", false, "Hostile", false));
        assertThat(hostile.username()).isEqualTo("user-subhostile99");

        // Case-insensitive collision suffixing: second distinct subject wanting "OLAV" gets suffixed
        var collision = userService.upsert(t, new UserService.ClaimView(
                "sub-col2", "OLAV", "olav2@example.test", false, "Olav 2", false));
        assertThat(collision.username()).isEqualTo("OLAV-subcol");
        // Re-upserting the suffixed user keeps their suffixed handle instead of violating uk_users_username_lower
        var collisionAgain = userService.upsert(t, new UserService.ClaimView(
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
                    return userService.upsert(t, new UserService.ClaimView(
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
                    return userService.upsert(t, new UserService.ClaimView(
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
        assertThat(userService.findUnchanged(t, new UserService.ClaimView(
                "sub-email-1", "olav", "olav@example.test", true, "Olav", false))).isPresent();
        assertThat(userService.findUnchanged(t, new UserService.ClaimView(
                "sub-email-1", "olav", "olav@example.test", true, "Olav", true))).isEmpty();

        // Unverified email with new subject must NOT hijack the existing account
        var unverified = userService.upsert(t, new UserService.ClaimView(
                "new-unverified-sub", "otheruser", "olav@example.test", false, "Other", false));
        assertThat(unverified.id()).isNotEqualTo(emailUser.id());

        // Default ichat.identity.link-by-verified-email=false must NOT relink even with a verified email
        var defaultSolo = userService.upsert(t, new UserService.ClaimView(
                "default-solo-old-sub", "defsolo", "defsolo@example.test", true, "Default Solo", false));
        var defaultNotRelinked = userService.upsert(t, new UserService.ClaimView(
                "default-solo-new-sub", "defsolo2", "defsolo@example.test", true, "Default Solo 2", false));
        assertThat(defaultNotRelinked.id()).isNotEqualTo(defaultSolo.id());
        assertThat(defaultNotRelinked.subject()).isEqualTo("default-solo-new-sub");

        // When ichat.identity.link-by-verified-email=true (opt-in realm migration), a single account
        // with verified email DOES relink when a new subject arrives
        var optInRelinkService = new UserService(users, txManager, null, true);
        var solo = optInRelinkService.upsert(t, new UserService.ClaimView(
                "solo-old-sub", "solouser", "solo@example.test", true, "Solo", false));
        var relinked = optInRelinkService.upsert(t, new UserService.ClaimView(
                "solo-new-sub", "solouser", "solo@example.test", true, "Solo", false));
        assertThat(relinked.id()).isEqualTo(solo.id());
        assertThat(relinked.subject()).isEqualTo("solo-new-sub");
    }
}
