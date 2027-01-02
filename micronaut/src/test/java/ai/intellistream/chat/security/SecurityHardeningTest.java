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

import ai.intellistream.chat.config.ProxyAwareCookieSessionStrategy;
import ai.intellistream.chat.config.TrustedProxyHttpHostResolver;
import ai.intellistream.chat.config.TrustedProxyPolicy;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.KeycloakAdminClient;
import ai.intellistream.chat.repository.TenantRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.web.ApiKeyRestController;
import ai.intellistream.chat.web.dto.CreateApiKeyRequest;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import io.micronaut.context.event.ApplicationEventPublisher;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.cookie.SameSite;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.http.simple.SimpleHttpRequest;
import io.micronaut.json.JsonMapper;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.security.token.Claims;
import io.micronaut.security.token.config.TokenConfigurationProperties;
import io.micronaut.session.InMemorySessionStore;
import io.micronaut.session.Session;
import io.micronaut.session.SessionStore;
import io.micronaut.session.http.CookieHttpSessionIdGenerator;
import io.micronaut.session.http.HttpSessionConfiguration;
import io.micronaut.session.http.HttpSessionFilter;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused unit regression tests for Wave B security hardening invariants:
 * JWT {@code iss}/{@code sub}/{@code typ} validation, {@link BearerJwtAuthenticationFactory},
 * {@link OidcSessionRefreshService} issuer checks, in-place WS session revalidation, logout
 * session destruction, {@link TrustedProxyPolicy} CIDR/header handling, and
 * {@link KeycloakAdminClient} multi-tenant fail-fast.
 */
class SecurityHardeningTest {

    private static final String ISSUER = "https://auth.example.test/realms/ichat-realm";

    @Test
    void bearerJwtClientValidatorEnforcesIssSubTypAndOidcCallbackDistinction() {
        var validator = new BearerJwtClientValidator("ichat-client", "ichat-client", ISSUER + "/");
        HttpRequest<?> bearerReq = HttpRequest.GET("/api/me").bearerAuth("eyJ.tok.sig");
        HttpRequest<?> oidcCallbackReq = HttpRequest.GET("/login/oauth2/code/keycloak");

        // Valid Bearer access token (with and without explicit typ="Bearer", trailing-slash normalized iss)
        assertThat(validator.validate(claimsMap(ISSUER, "sub-1", "Bearer", "ichat-client"), bearerReq)).isTrue();
        assertThat(validator.validate(claimsMap(ISSUER + "/", "sub-1", null, "ichat-client"), bearerReq)).isTrue();

        // typ="ID" MUST be rejected on Bearer API requests, but accepted on non-Bearer OIDC callbacks
        assertThat(validator.validate(claimsMap(ISSUER, "sub-1", "ID", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap(ISSUER, "sub-1", "ID", "ichat-client"), oidcCallbackReq)).isTrue();
        assertThat(validator.validate(claimsMap(ISSUER, "sub-1", "ID", "ichat-client"), null)).isTrue();

        // typ="Refresh", "Offline", unknown, blank, or non-string rejected on EVERY path
        for (Object badTyp : List.of("Refresh", "Offline", "refresh", "unknown", "", "   ", 42)) {
            assertThat(validator.validate(claimsMap(ISSUER, "sub-1", badTyp, "ichat-client"), bearerReq))
                    .as("Bearer request must reject typ=%s", badTyp).isFalse();
            assertThat(validator.validate(claimsMap(ISSUER, "sub-1", badTyp, "ichat-client"), oidcCallbackReq))
                    .as("OIDC callback must reject typ=%s", badTyp).isFalse();
            assertThat(validator.validate(claimsMap(ISSUER, "sub-1", badTyp, "ichat-client"), null))
                    .as("Null request must reject typ=%s", badTyp).isFalse();
        }

        // Wrong, missing, blank, or non-string iss rejected
        assertThat(validator.validate(claimsMap("https://evil.example/realms/ichat-realm", "sub-1", "Bearer", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap(null, "sub-1", "Bearer", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap("", "sub-1", "Bearer", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap(123, "sub-1", "Bearer", "ichat-client"), bearerReq)).isFalse();

        // Blank, missing, or non-string sub rejected
        assertThat(validator.validate(claimsMap(ISSUER, null, "Bearer", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap(ISSUER, "", "Bearer", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap(ISSUER, "   ", "Bearer", "ichat-client"), bearerReq)).isFalse();
        assertThat(validator.validate(claimsMap(ISSUER, 456, "Bearer", "ichat-client"), bearerReq)).isFalse();

        // Blank issuer config fails fast at startup
        assertThatThrownBy(() -> new BearerJwtClientValidator("ichat-client", "ichat-client", "  "))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void bearerJwtAuthenticationFactoryRejectsIdRefreshAndOfflineTokens() {
        var factory = new BearerJwtAuthenticationFactory(
                new TokenConfigurationProperties(), new KeycloakRolesFinder(), new KeycloakOrgClaimsParser());

        var bearerJwt = new PlainJWT(new JWTClaimsSet.Builder()
                .subject("sub-alice")
                .issuer(ISSUER)
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .claim("preferred_username", "alice")
                .claim("typ", "Bearer")
                .build());
        var bearerAuth = factory.createAuthentication(bearerJwt);
        assertThat(bearerAuth).isPresent();
        assertThat(bearerAuth.get()).isInstanceOf(BearerJwtAuthentication.class);
        assertThat(((BearerJwtAuthentication) bearerAuth.get()).getExpiresAt()).isNotNull();

        var noTypJwt = new PlainJWT(new JWTClaimsSet.Builder()
                .subject("sub-alice")
                .issuer(ISSUER)
                .claim("preferred_username", "alice")
                .build());
        assertThat(factory.createAuthentication(noTypJwt)).isPresent();

        for (String badTyp : List.of("ID", "Refresh", "Offline", "id", "other")) {
            var badJwt = new PlainJWT(new JWTClaimsSet.Builder()
                    .subject("sub-alice")
                    .issuer(ISSUER)
                    .claim("preferred_username", "alice")
                    .claim("typ", badTyp)
                    .build());
            assertThat(factory.createAuthentication(badJwt))
                    .as("BearerJwtAuthenticationFactory must reject typ=%s", badTyp)
                    .isEmpty();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void oidcSessionRefreshRejectsIssuerMismatchOnRefreshedTokens() throws Exception {
        var sessionConfig = new HttpSessionConfiguration();
        var sessionStore = newSessionStore(sessionConfig);
        Session session = sessionStore.newSession();
        long initialNow = 1_000_000L;
        AtomicLong clock = new AtomicLong(initialNow);

        Authentication initialAuth = sessionAuth("sub-alice", "alice", "rt-1", initialNow - 600_000L,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/members"))));
        session.put(SecurityFilter.AUTHENTICATION, initialAuth);
        sessionStore.save(session).join();

        String evilJwt = new PlainJWT(new JWTClaimsSet.Builder()
                .subject("sub-alice")
                .issuer("https://evil.attacker/realms/ichat-realm")
                .claim("preferred_username", "alice")
                .claim("organization", Map.of("globex", Map.of("id", "org-globex", "groups", List.of("/workspace-admins"))))
                .build()).serialize();

        HttpClient mockHttp = mock(HttpClient.class);
        java.net.http.HttpResponse<String> mockResp = mock(java.net.http.HttpResponse.class);
        when(mockResp.statusCode()).thenReturn(200);
        when(mockResp.body()).thenReturn(JsonMapper.createDefault().writeValueAsString(Map.of(
                "access_token", evilJwt,
                "id_token", evilJwt,
                "refresh_token", "rt-evil")));
        when(mockHttp.send(any(), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(mockResp);

        var service = new OidcSessionRefreshService(
                new KeycloakOrgClaimsParser(), new KeycloakRolesFinder(),
                mock(UserRepository.class), mock(TenantRepository.class), mock(ApiKeyService.class),
                null, sessionStore, true, ISSUER, "ichat-client", "secret",
                Duration.ofMinutes(5), mockHttp, JsonMapper.createDefault(), clock::get);

        var req = new SimpleHttpRequest<>(HttpMethod.GET, "/api/me", null);
        req.setAttribute(HttpSessionFilter.SESSION_ATTRIBUTE, session);

        var outcome = service.refreshIfDue(req, initialAuth);
        assertThat(outcome).isInstanceOf(OidcSessionRefreshService.RefreshOutcome.Current.class);
        Authentication resulting = ((OidcSessionRefreshService.RefreshOutcome.Current) outcome).authentication();
        // Must NOT adopt evil issuer's refresh token or orgs; must mark transient failure backoff
        assertThat(resulting.getAttributes().get(KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN)).isEqualTo("rt-1");
        assertThat(resulting.getAttributes().get("ichat.orgRefreshFailed")).isEqualTo(Boolean.TRUE);
        assertThat(KeycloakOpenIdAuthenticationMapper.organizationsOf(resulting, new KeycloakOrgClaimsParser()))
                .extracting(KeycloakOrgMembership::keycloakOrgId)
                .containsExactly("org-acme");
    }

    @Test
    @SuppressWarnings("unchecked")
    void oidcSessionRevalidateSessionForTenantCoversValidInvalidAndTransientError() throws Exception {
        var sessionConfig = new HttpSessionConfiguration();
        var sessionStore = newSessionStore(sessionConfig);
        long now = 2_000_000L;
        AtomicLong clock = new AtomicLong(now);

        Tenant acme = new Tenant(10L, "org-acme", "acme", "Acme", null, true, Instant.now(), Instant.now());
        TenantRepository tenantRepo = mock(TenantRepository.class);
        when(tenantRepo.findById(10L)).thenReturn(Optional.of(acme));

        HttpClient mockHttp = mock(HttpClient.class);
        var service = new OidcSessionRefreshService(
                new KeycloakOrgClaimsParser(), new KeycloakRolesFinder(),
                mock(UserRepository.class), tenantRepo, mock(ApiKeyService.class),
                null, sessionStore, true, ISSUER, "ichat-client", "secret",
                Duration.ofMinutes(5), mockHttp, JsonMapper.createDefault(), clock::get);

        // 1. Missing session -> INVALID
        assertThat(service.revalidateSessionForTenant("nonexistent", 10L, "sub-alice"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.INVALID);

        // 2. Active fresh session with matching subject & acme membership -> VALID
        Session sValid = sessionStore.newSession();
        sValid.put(SecurityFilter.AUTHENTICATION, sessionAuth("sub-alice", "alice", "rt-ok", now,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/members")))));
        sessionStore.save(sValid).join();
        assertThat(service.revalidateSessionForTenant(sValid.getId(), 10L, "sub-alice"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.VALID);

        // 3. Subject swap on same HTTP session -> INVALID
        assertThat(service.revalidateSessionForTenant(sValid.getId(), 10L, "sub-bob"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.INVALID);

        // 4. Org removed from session -> INVALID
        Session sRemovedOrg = sessionStore.newSession();
        sRemovedOrg.put(SecurityFilter.AUTHENTICATION, sessionAuth("sub-alice", "alice", "rt-ok", now,
                Map.of("globex", Map.of("id", "org-globex", "groups", List.of("/members")))));
        sessionStore.save(sRemovedOrg).join();
        assertThat(service.revalidateSessionForTenant(sRemovedOrg.getId(), 10L, "sub-alice"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.INVALID);

        // 5. Transient Keycloak 503 during due refresh -> TRANSIENT_ERROR, and immediate re-check
        //    during the 30s backoff window ALSO returns TRANSIENT_ERROR (never grants full lease on stale claims)
        Session sDue = sessionStore.newSession();
        sDue.put(SecurityFilter.AUTHENTICATION, sessionAuth("sub-alice", "alice", "rt-503", now - 600_000L,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/members")))));
        sessionStore.save(sDue).join();

        java.net.http.HttpResponse<String> resp503 = mock(java.net.http.HttpResponse.class);
        when(resp503.statusCode()).thenReturn(503);
        when(resp503.body()).thenReturn("Service Unavailable");
        when(mockHttp.send(any(), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(resp503);

        assertThat(service.revalidateSessionForTenant(sDue.getId(), 10L, "sub-alice"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.TRANSIENT_ERROR);
        // 5 seconds later (still inside 30s backoff window): must STILL be TRANSIENT_ERROR, not VALID
        clock.addAndGet(5_000L);
        assertThat(service.revalidateSessionForTenant(sDue.getId(), 10L, "sub-alice"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.TRANSIENT_ERROR);

        // 6. Logged-out session (authentication cleared) -> INVALID
        sValid.remove(SecurityFilter.AUTHENTICATION);
        assertThat(service.revalidateSessionForTenant(sValid.getId(), 10L, "sub-alice"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.INVALID);
    }

    @Test
    @SuppressWarnings("unchecked")
    void oidcSessionForcedRevalidationEnforcesImmediateRefreshAndFailsClosedOnApiKeyCreate() throws Exception {
        var sessionConfig = new HttpSessionConfiguration();
        var sessionStore = newSessionStore(sessionConfig);
        long now = 5_000_000L;
        AtomicLong clock = new AtomicLong(now);

        Tenant acme = new Tenant(10L, "org-acme", "acme", "Acme", null, true, Instant.now(), Instant.now());
        TenantRepository tenantRepo = mock(TenantRepository.class);
        when(tenantRepo.findById(10L)).thenReturn(Optional.of(acme));

        User departingRow = User.createNew(10L, "sub-depart", "depart", "depart@example.test", true, "Depart", true);
        User managedDepart = new User(
                99L, 10L, departingRow.subject(), departingRow.username(), departingRow.email(), true,
                departingRow.displayName(), departingRow.createdAt(), departingRow.theme(), false,
                null, null, null, departingRow.hourCycle(), departingRow.dateStyle(), false,
                departingRow.notifyDefault(), departingRow.notifyDmDefault(), true, null, null,
                null, null, null, null, true, null, null, null);
        UserRepository userRepo = mock(UserRepository.class);
        when(userRepo.findAllBySubject("sub-depart")).thenReturn(List.of(managedDepart));
        ApiKeyService apiKeyService = mock(ApiKeyService.class);

        HttpClient mockHttp = mock(HttpClient.class);
        var service = new OidcSessionRefreshService(
                new KeycloakOrgClaimsParser(), new KeycloakRolesFinder(),
                userRepo, tenantRepo, apiKeyService,
                null, sessionStore, true, ISSUER, "ichat-client", "secret",
                Duration.ofMinutes(5), mockHttp, JsonMapper.createDefault(), clock::get);

        // 1. Departing admin has a RECENTLY refreshed session (lastRefreshAt = now, inside 5m interval)
        Session sDepart = sessionStore.newSession();
        Authentication freshDepartAuth = sessionAuth("sub-depart", "depart", "rt-depart", now,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/workspace-admins"))));
        sDepart.put(SecurityFilter.AUTHENTICATION, freshDepartAuth);
        sDepart.put(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID, 10L);
        sDepart.put(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG, "acme");
        sessionStore.save(sDepart).join();

        // Mark forced revalidation (as BanService.revokeCredentials does BEFORE revoking keys)
        service.forceRevalidationForSubject("sub-depart");
        assertThat(service.isForcedRevalidationPending(freshDepartAuth)).isTrue();

        // 1a. Transient Keycloak 503 during forced refresh -> ApiKeyRestController.create FAILS CLOSED
        java.net.http.HttpResponse<String> resp503 = mock(java.net.http.HttpResponse.class);
        when(resp503.statusCode()).thenReturn(503);
        when(resp503.body()).thenReturn("Service Unavailable");
        when(mockHttp.send(any(), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(resp503);

        var req503 = HttpRequest.POST("/api/profile/api-keys", Map.of("name", "sneaky", "expiryDays", 30));
        req503.setAttribute(io.micronaut.session.http.HttpSessionFilter.SESSION_ATTRIBUTE, sDepart);
        var outcome503 = service.refreshIfDue(req503, freshDepartAuth);
        assertThat(outcome503).isInstanceOf(OidcSessionRefreshService.RefreshOutcome.Current.class);
        Authentication after503Auth = ((OidcSessionRefreshService.RefreshOutcome.Current) outcome503).authentication();
        assertThat(service.isForcedRevalidationPending(after503Auth)).isTrue();

        var apiKeyController = new ApiKeyRestController(
                apiKeyService, mock(CurrentUser.class), new RateLimiter(false), service);
        var tenantCtx = new TenantContext(10L, "acme", "Acme", "org-acme", true, List.of());
        assertThatThrownBy(() -> apiKeyController.create(new CreateApiKeyRequest("sneaky", 30), after503Auth, tenantCtx))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(service.revalidateSessionForTenant(sDepart.getId(), 10L, "sub-depart"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.TRANSIENT_ERROR);

        // 2. Fresh recently-refreshed session whose Keycloak org membership was removed:
        //    immediate probe (same millisecond, NOT waiting 5m!) calls Keycloak, strips org-acme,
        //    clears active tenant, and rejects WS revalidation as INVALID.
        Session sRemoved = sessionStore.newSession();
        Authentication freshRemovedAuth = sessionAuth("sub-depart", "depart", "rt-removed", now,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/workspace-admins"))));
        sRemoved.put(SecurityFilter.AUTHENTICATION, freshRemovedAuth);
        sRemoved.put(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID, 10L);
        sRemoved.put(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG, "acme");
        sessionStore.save(sRemoved).join();

        String removedOrgIdToken = plainJwt(Map.of(
                "iss", ISSUER,
                "sub", "sub-depart",
                "preferred_username", "depart",
                "organization", Map.of()));
        java.net.http.HttpResponse<String> respRemoved = mock(java.net.http.HttpResponse.class);
        when(respRemoved.statusCode()).thenReturn(200);
        when(respRemoved.body()).thenReturn("{\"id_token\":\"" + removedOrgIdToken + "\",\"expires_in\":300}");
        when(mockHttp.send(any(), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(respRemoved);

        var probeReq = HttpRequest.GET("/api/session");
        probeReq.setAttribute(io.micronaut.session.http.HttpSessionFilter.SESSION_ATTRIBUTE, sRemoved);
        var probeOutcome = service.refreshIfDue(probeReq, freshRemovedAuth);
        assertThat(probeOutcome).isInstanceOf(OidcSessionRefreshService.RefreshOutcome.Current.class);
        Authentication refreshedRemoved = ((OidcSessionRefreshService.RefreshOutcome.Current) probeOutcome).authentication();
        assertThat(KeycloakOpenIdAuthenticationMapper.organizationsOf(refreshedRemoved, new KeycloakOrgClaimsParser()))
                .isEmpty();
        assertThat(sRemoved.get(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID, Long.class)).isEmpty();
        assertThat(service.revalidateSessionForTenant(sRemoved.getId(), 10L, "sub-depart"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.INVALID);

        // 3. Active peer admin still in org-acme: forced refresh succeeds cleanly and clears pending state
        Session sPeer = sessionStore.newSession();
        Authentication freshPeerAuth = sessionAuth("sub-peer", "peer", "rt-peer", now,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/workspace-admins"))));
        sPeer.put(SecurityFilter.AUTHENTICATION, freshPeerAuth);
        sessionStore.save(sPeer).join();

        service.forceRevalidationForSubject("sub-peer");
        assertThat(service.isForcedRevalidationPending(freshPeerAuth)).isTrue();
        String activePeerIdToken = plainJwt(Map.of(
                "iss", ISSUER,
                "sub", "sub-peer",
                "preferred_username", "peer",
                "organization", Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/workspace-admins")))));
        java.net.http.HttpResponse<String> respPeer = mock(java.net.http.HttpResponse.class);
        when(respPeer.statusCode()).thenReturn(200);
        when(respPeer.body()).thenReturn("{\"id_token\":\"" + activePeerIdToken + "\",\"expires_in\":300}");
        when(mockHttp.send(any(), any(java.net.http.HttpResponse.BodyHandler.class))).thenReturn(respPeer);

        var peerReq = HttpRequest.GET("/api/session");
        peerReq.setAttribute(io.micronaut.session.http.HttpSessionFilter.SESSION_ATTRIBUTE, sPeer);
        var peerOutcome = service.refreshIfDue(peerReq, freshPeerAuth);
        Authentication refreshedPeer = ((OidcSessionRefreshService.RefreshOutcome.Current) peerOutcome).authentication();
        assertThat(service.isForcedRevalidationPending(refreshedPeer)).isFalse();
        assertThat(service.revalidateSessionForTenant(sPeer.getId(), 10L, "sub-peer"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.VALID);

        // 4. Pre-revocation / same-second / missing-iat Bearer JWTs MUST fail closed on API-key creation,
        //    while a post-revocation JWT (strictly later epoch second) is permitted.
        long markSec = Math.floorDiv(now, 1000L);
        var preRevokeJwt = new BearerJwtAuthentication(
                Authentication.build("depart", List.of("ROLE_USER"), Map.of("sub", "sub-depart", "iat", markSec - 1)),
                List.of(new KeycloakOrgMembership("org-acme", "acme", List.of("/workspace-admins"))));
        var sameSecondJwt = new BearerJwtAuthentication(
                Authentication.build("depart", List.of("ROLE_USER"), Map.of("sub", "sub-depart", "iat", markSec)),
                List.of(new KeycloakOrgMembership("org-acme", "acme", List.of("/workspace-admins"))));
        var missingIatJwt = new BearerJwtAuthentication(
                Authentication.build("depart", List.of("ROLE_USER"), Map.of("sub", "sub-depart")),
                List.of(new KeycloakOrgMembership("org-acme", "acme", List.of("/workspace-admins"))));
        var postRevokeJwt = new BearerJwtAuthentication(
                Authentication.build("depart", List.of("ROLE_USER"), Map.of("sub", "sub-depart", "iat", markSec + 1)),
                List.of(new KeycloakOrgMembership("org-acme", "acme", List.of("/workspace-admins"))));

        assertThat(service.isForcedRevalidationPending(preRevokeJwt)).isTrue();
        assertThat(service.isForcedRevalidationPending(sameSecondJwt)).isTrue();
        assertThat(service.isForcedRevalidationPending(missingIatJwt)).isTrue();
        assertThat(service.isForcedRevalidationPending(postRevokeJwt)).isFalse();
        assertThatThrownBy(() -> apiKeyController.create(new CreateApiKeyRequest("jwt-pre", 30), preRevokeJwt, tenantCtx))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> apiKeyController.create(new CreateApiKeyRequest("jwt-same", 30), sameSecondJwt, tenantCtx))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> apiKeyController.create(new CreateApiKeyRequest("jwt-noiat", 30), missingIatJwt, tenantCtx))
                .isInstanceOf(AccessDeniedException.class);

        // 5. Non-refreshable session (no refresh token) with an unresolved forced mark is immediately
        //    invalidated on both HTTP refreshIfDue AND WS revalidateSessionForTenant.
        Session sNoRefresh = sessionStore.newSession();
        Authentication noRefreshAuth = sessionAuth("sub-depart", "depart", null, now,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/workspace-admins"))));
        sNoRefresh.put(SecurityFilter.AUTHENTICATION, noRefreshAuth);
        sessionStore.save(sNoRefresh).join();

        assertThat(service.revalidateSessionForTenant(sNoRefresh.getId(), 10L, "sub-depart"))
                .isEqualTo(OidcSessionRefreshService.RevalidationResult.INVALID);
        assertThat(sNoRefresh.get(SecurityFilter.AUTHENTICATION, Authentication.class)).isEmpty();

        Session sNoRefreshHttp = sessionStore.newSession();
        sNoRefreshHttp.put(SecurityFilter.AUTHENTICATION, noRefreshAuth);
        sessionStore.save(sNoRefreshHttp).join();
        var noRefreshReq = HttpRequest.GET("/admin");
        noRefreshReq.setAttribute(io.micronaut.session.http.HttpSessionFilter.SESSION_ATTRIBUTE, sNoRefreshHttp);
        assertThat(service.refreshIfDue(noRefreshReq, noRefreshAuth))
                .isInstanceOf(OidcSessionRefreshService.RefreshOutcome.Invalidated.class);
        assertThat(sNoRefreshHttp.get(SecurityFilter.AUTHENTICATION, Authentication.class)).isEmpty();
    }

    @Test
    void oidcSessionInvalidateSessionsForSubjectImmediatelyInvalidatesSupersededSession() {
        var sessionConfig = new HttpSessionConfiguration();
        var sessionStore = newSessionStore(sessionConfig);
        long now = 6_000_000L;
        AtomicLong clock = new AtomicLong(now);

        var service = new OidcSessionRefreshService(
                new KeycloakOrgClaimsParser(), new KeycloakRolesFinder(),
                mock(UserRepository.class), mock(TenantRepository.class), mock(ApiKeyService.class),
                null, sessionStore, false, ISSUER, "ichat-client", "",
                Duration.ofMinutes(5), null, JsonMapper.createDefault(), clock::get);

        Session sOld = sessionStore.newSession();
        Authentication oldAuth = sessionAuth("relink-old-sub", "alice", null, now,
                Map.of("acme", Map.of("id", "org-acme", "groups", List.of("/members"))));
        sOld.put(SecurityFilter.AUTHENTICATION, oldAuth);
        sessionStore.save(sOld).join();

        service.invalidateSessionsForSubject("relink-old-sub");

        var req = HttpRequest.GET("/api/session");
        req.setAttribute(io.micronaut.session.http.HttpSessionFilter.SESSION_ATTRIBUTE, sOld);
        assertThat(service.refreshIfDue(req, oldAuth))
                .isInstanceOf(OidcSessionRefreshService.RefreshOutcome.Invalidated.class);
        assertThat(sOld.get(SecurityFilter.AUTHENTICATION, Authentication.class)).isEmpty();
    }

    @Test
    void oidcSessionLogoutDestroysSessionClearsFlashAndErrorAndEmitsExpiredCookie() {
        var sessionConfig = new HttpSessionConfiguration();
        sessionConfig.setCookieSameSite(SameSite.Strict);
        var sessionStore = newSessionStore(sessionConfig);
        Session session = sessionStore.newSession();
        session.put(SecurityFilter.AUTHENTICATION, Authentication.build("alice"));
        session.put(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID, 1L);
        session.put(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG, "acme");
        session.put("ichat.flash", "Saved settings");
        session.put("ichat.error", "Previous error");
        sessionStore.save(session).join();
        String sid = session.getId();

        var service = new OidcSessionRefreshService(
                new KeycloakOrgClaimsParser(), new KeycloakRolesFinder(),
                mock(UserRepository.class), mock(TenantRepository.class), mock(ApiKeyService.class),
                null, sessionStore, false, ISSUER, "ichat-client", "",
                Duration.ofMinutes(5), null, JsonMapper.createDefault(), System::currentTimeMillis);

        var req = new SimpleHttpRequest<>(HttpMethod.POST, "/logout", null);
        req.setAttribute(HttpSessionFilter.SESSION_ATTRIBUTE, session);
        req.setAttribute(SecurityFilter.AUTHENTICATION, Authentication.build("alice"));

        service.logout(req);

        assertThat(session.get(SecurityFilter.AUTHENTICATION)).isEmpty();
        assertThat(session.get(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID)).isEmpty();
        assertThat(session.get(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG)).isEmpty();
        assertThat(session.get("ichat.flash")).isEmpty();
        assertThat(session.get("ichat.error")).isEmpty();
        assertThat(session.isExpired()).isTrue();
        assertThat(req.getAttribute(SecurityFilter.AUTHENTICATION)).isEmpty();
        assertThat(sessionStore.findSession(sid).join()).isEmpty();

        // ProxyAwareCookieSessionStrategy emits SESSION=; Max-Age=0 for the expired session
        var strategy = new ProxyAwareCookieSessionStrategy(sessionConfig, new CookieHttpSessionIdGenerator(sessionConfig));
        MutableHttpResponse<String> resp = HttpResponse.ok();
        strategy.encodeId(req, resp, session);
        assertThat(resp.getHeaders().get(HttpHeaders.SET_COOKIE))
                .contains("SESSION=")
                .contains("Max-Age=0");
    }

    @Test
    void trustedProxyPolicyEnforcesCustomCidrsNoneInvalidFailFastDuplicateHeadersAndEmptyXffSegments() throws Exception {
        // Custom CIDR allowlist (IPv4 + IPv6)
        var custom = TrustedProxyPolicy.parse("10.20.0.0/16, 2001:db8:1::/48");
        assertThat(custom.isTrusted(InetAddress.ofLiteral("10.20.5.9"))).isTrue();
        assertThat(custom.isTrusted(InetAddress.ofLiteral("2001:db8:1::42"))).isTrue();
        assertThat(custom.isTrusted(InetAddress.ofLiteral("127.0.0.1"))).isFalse();
        assertThat(custom.isTrusted(InetAddress.ofLiteral("10.21.0.1"))).isFalse();
        assertThat(custom.isTrusted(InetAddress.ofLiteral("2001:db8:2::1"))).isFalse();

        // "none" trusts nobody (not even loopback)
        var none = TrustedProxyPolicy.parse("none");
        assertThat(none.isTrusted(InetAddress.ofLiteral("127.0.0.1"))).isFalse();
        assertThat(none.isTrusted(InetAddress.ofLiteral("::1"))).isFalse();
        var loopbackReq = requestWithPeer(InetAddress.ofLiteral("127.0.0.1"))
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-For", "198.51.100.7");
        assertThat(none.isEffectivelyHttps(loopbackReq)).isFalse();
        assertThat(none.resolveClientIp(loopbackReq)).isEqualTo("127.0.0.1");

        // Invalid CIDRs fail fast
        for (String bad : List.of("not-a-cidr", "10.0.0.1/33", "10.0.0.1/-1", "::1/129", "proxy.internal/24", "/24", "10.0.0.1/abc")) {
            assertThatThrownBy(() -> TrustedProxyPolicy.parse(bad))
                    .as("Expected invalid CIDR '%s' to fail fast", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Duplicate X-Forwarded-* header lines: joined in wire order so rightmost header line wins
        var dupHeadersReq = requestWithPeer(InetAddress.ofLiteral("10.20.0.5"))
                .header("Host", "internal:8080")
                .header("X-Forwarded-Proto", "http")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "spoofed.evil")
                .header("X-Forwarded-Host", "edge.example.test")
                .header("X-Forwarded-Port", "80")
                .header("X-Forwarded-Port", "8443");
        var hostCfg = new HttpServerConfiguration.HostResolutionConfiguration();
        hostCfg.setProtocolHeader("X-Forwarded-Proto");
        hostCfg.setHostHeader("X-Forwarded-Host");
        hostCfg.setPortHeader("X-Forwarded-Port");
        hostCfg.setPortInHost(true);
        assertThat(custom.isEffectivelyHttps(dupHeadersReq)).isTrue();
        assertThat(TrustedProxyHttpHostResolver.resolveRequestOrigin(dupHeadersReq, hostCfg, custom))
                .hasValue("https://edge.example.test:8443");

        // Reverse duplicate order (client spoofed https on first line, proxy appended http on second) -> http wins
        var dupDowngradedReq = requestWithPeer(InetAddress.ofLiteral("10.20.0.5"))
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Proto", "http");
        assertThat(custom.isEffectivelyHttps(dupDowngradedReq)).isFalse();

        // Empty trailing X-Forwarded-For segments & duplicate XFF header lines are skipped cleanly
        var trailingEmptyXff = requestWithPeer(InetAddress.ofLiteral("10.20.0.5"))
                .header("X-Forwarded-For", "203.0.113.1, 198.51.100.7")
                .header("X-Forwarded-For", "10.20.1.2, , ");
        assertThat(custom.resolveClientIp(trailingEmptyXff)).isEqualTo("198.51.100.7");
    }

    @Test
    void keycloakAdminClientInjectConstructorFailsFastWhenEnabledInMultiTenantMode() {
        assertThatThrownBy(() -> new KeycloakAdminClient(
                true, ISSUER, "ichat-client", "secret", "", 5000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("multi-tenant");

        assertThatCode(() -> new KeycloakAdminClient(
                false, ISSUER, "ichat-client", "secret", "", 5000L))
                .doesNotThrowAnyException();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static SessionStore<Session> newSessionStore(HttpSessionConfiguration config) {
        SessionStore raw = new InMemorySessionStore(
                () -> java.util.UUID.randomUUID().toString(),
                config,
                ApplicationEventPublisher.noOp(),
                ApplicationEventPublisher.noOp(),
                ApplicationEventPublisher.noOp(),
                ApplicationEventPublisher.noOp());
        return (SessionStore<Session>) raw;
    }

    private static Claims claimsMap(Object iss, Object sub, Object typ, Object azp) {
        Claims c = mock(Claims.class);
        when(c.get("iss")).thenReturn(iss);
        when(c.get("sub")).thenReturn(sub);
        when(c.get("typ")).thenReturn(typ);
        when(c.get("azp")).thenReturn(azp);
        return c;
    }

    private static String plainJwt(Map<String, Object> claims) {
        var b = new JWTClaimsSet.Builder();
        claims.forEach(b::claim);
        return new PlainJWT(b.build()).serialize();
    }

    private static Authentication sessionAuth(String sub, String username, String refreshToken,
                                              long lastRefreshAt, Map<String, Object> orgClaim) {
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("sub", sub);
        attrs.put("preferred_username", username);
        attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN, refreshToken);
        attrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT, lastRefreshAt);
        attrs.put(KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, orgClaim);
        return Authentication.build(username, List.of(KeycloakRolesFinder.ROLE_USER), attrs);
    }

    private static SimpleHttpRequest<Object> requestWithPeer(InetAddress peer) {
        return new SimpleHttpRequest<>(HttpMethod.GET, "/api/me", null) {
            @Override
            public InetSocketAddress getRemoteAddress() {
                return new InetSocketAddress(peer, 44444);
            }
        };
    }
}
