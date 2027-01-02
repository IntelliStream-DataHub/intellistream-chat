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
import ai.intellistream.chat.repository.TenantRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.ws.WsHub;
import com.nimbusds.jwt.JWTParser;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.json.JsonMapper;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.security.handlers.LogoutHandler;
import io.micronaut.session.Session;
import io.micronaut.session.SessionStore;
import io.micronaut.session.http.SessionForRequest;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Periodically refreshes browser OIDC session organization memberships and org-admin group status
 * via Keycloak's back-channel {@code grant_type=refresh_token} endpoint on active HTTP requests
 * AND during in-place WebSocket session revalidation ({@link #revalidateSessionForTenant}).
 *
 * <p>Concurrency &amp; safety invariants:
 * <ul>
 *   <li>Implements {@link LogoutHandler} sharing the exact same per-session stripe lock as
 *       session-attribute reads/writes, and releases the lock during the blocking Keycloak HTTP
 *       round-trip and DB calls while deduplicating concurrent tabs via {@code inFlightSessions}.
 *       Before every {@code session.put}, it verifies under the stripe lock that the session is not
 *       expired and still holds the exact same {@link Authentication} reference that initiated the
 *       refresh, preventing an in-flight refresh from resurrecting a logged-out session or
 *       silently replacing a newer authentication.</li>
 *   <li>Validates OIDC Core §12.2 subject continuity (at least one refreshed token must carry
 *       {@code sub}, and every present {@code sub} must match the current session's {@code sub})
 *       and verifies refreshed token {@code iss} matches the configured Keycloak issuer URI.</li>
 *   <li>Only invalidates the session on {@code invalid_grant} / {@code invalid_token}; client auth
 *       failures ({@code invalid_client}, {@code unauthorized_client}) and transient 5xx/I/O errors
 *       back off for 30s without signing out active users.</li>
 *   <li>Reconciles persisted tenant user rows against fresh non-malformed organization claims on
 *       every clean refresh, disconnecting WebSockets and revoking personal API keys in dropped
 *       real Keycloak organizations (exempting only the unmigrated V22 literal placeholder
 *       {@link Tenant#DEFAULT_KEYCLOAK_ORG_ID}). If revocation encounters a transient error, the
 *       refresh timestamp is set to retry after 30s so revocation is never permanently lost.
 *       Hidden browser tabs with an open WebSocket are also revalidated in place via
 *       {@link #revalidateSessionForTenant} ahead of their lease deadline; API-key-only clients
 *       without browser activity are revoked immediately when an admin suspends the user in {@code /admin}.</li>
 * </ul>
 */
@Singleton
public class OidcSessionRefreshService implements LogoutHandler<HttpRequest<?>, MutableHttpResponse<?>> {

    private static final Logger log = LoggerFactory.getLogger(OidcSessionRefreshService.class);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final long TRANSIENT_ERROR_BACKOFF_MS = 30_000L;
    private static final int LOCK_STRIPES = 256;
    private static final String SESSION_FLASH_KEY = "ichat.flash";
    private static final String SESSION_ERROR_KEY = "ichat.error";
    private static final String ATTR_ORG_REFRESH_FAILED = "ichat.orgRefreshFailed";
    private static final String ATTR_LAST_CLEAN_ORG_REFRESH_AT = "ichat.lastCleanOrgRefreshAt";
    private static final String ATTR_FORCED_REVALIDATION_SEQ = "ichat.forcedRevalidationSeq";
    private static final String ATTR_FORCED_BACKOFF_SEQ = "ichat.forcedBackoffSeq";
    private static final String ATTR_FORCED_BACKOFF_UNTIL = "ichat.forcedBackoffUntil";
    private static final int MAX_SUBJECT_MARKS = 16_384;
    private static final Argument<Map<String, Object>> JSON_MAP = Argument.mapOf(String.class, Object.class);
    private static final List<String> PROFILE_CLAIMS = List.of(
            "preferred_username", "email", "email_verified", "name", "zoneinfo", "chat_max_upload_bytes");

    public sealed interface RefreshOutcome {
        record Current(Authentication authentication) implements RefreshOutcome {}
        record Invalidated() implements RefreshOutcome {}
    }

    /** Outcome of in-place WebSocket session revalidation without dropping healthy sockets/calls. */
    public enum RevalidationResult {
        /** Session is still authenticated and authorized for the socket's tenant; safe to extend lease. */
        VALID,
        /** Session expired, logged out, rejected by Keycloak, or removed from tenant; close socket. */
        INVALID,
        /** Transient lookup/Keycloak error or another tab is mid-refresh; retry after short backoff. */
        TRANSIENT_ERROR
    }

    private sealed interface InternalRefreshOutcome {
        record Current(Authentication authentication, boolean transientFailure) implements InternalRefreshOutcome {}
        record Invalidated() implements InternalRefreshOutcome {}
    }

    private record SubjectMark(long seq, long markedAtMs) {}

    private final KeycloakOrgClaimsParser orgClaimsParser;
    private final KeycloakRolesFinder rolesFinder;
    private final UserRepository users;
    private final TenantRepository tenants;
    private final ApiKeyService apiKeyService;
    private final @Nullable WsHub wsHub;
    private final @Nullable SessionStore<Session> sessionStore;
    private final boolean enabled;
    private final @Nullable String expectedIssuer;
    private final @Nullable String tokenUrl;
    private final @Nullable String clientBasicAuth;
    private final long refreshIntervalMs;
    private final @Nullable HttpClient http;
    private final JsonMapper jsonMapper;
    private final LongSupplier clockMillis;
    private final ReentrantLock[] lockStripes;
    private final Set<String> inFlightSessions = ConcurrentHashMap.newKeySet();
    private final AtomicLong subjectMarkSeq = new AtomicLong();
    private final ConcurrentHashMap<String, SubjectMark> forcedRevalidateBySubject = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SubjectMark> invalidatedBeforeBySubject = new ConcurrentHashMap<>();

    @Inject
    public OidcSessionRefreshService(
            KeycloakOrgClaimsParser orgClaimsParser,
            KeycloakRolesFinder rolesFinder,
            UserRepository users,
            TenantRepository tenants,
            ApiKeyService apiKeyService,
            @Nullable WsHub wsHub,
            @Nullable SessionStore<Session> sessionStore,
            @Value("${micronaut.security.oauth2.enabled:true}") boolean oidcEnabled,
            @Value("${ichat.security.keycloak.issuer-uri:}") String issuerUri,
            @Value("${ichat.security.keycloak.client-id:ichat-client}") String clientId,
            @Value("${micronaut.security.oauth2.clients.keycloak.client-secret:}") String clientSecret,
            @Value("${ichat.security.oidc.org-refresh-interval:5m}") Duration refreshInterval) {
        this(orgClaimsParser, rolesFinder, users, tenants, apiKeyService, wsHub, sessionStore,
                oidcEnabled, issuerUri, clientId, clientSecret, refreshInterval,
                oidcEnabled && issuerUri != null && !issuerUri.isBlank()
                        && clientSecret != null && !clientSecret.isBlank()
                        ? HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()
                        : null,
                JsonMapper.createDefault(),
                System::currentTimeMillis);
    }

    OidcSessionRefreshService(
            KeycloakOrgClaimsParser orgClaimsParser,
            KeycloakRolesFinder rolesFinder,
            UserRepository users,
            TenantRepository tenants,
            ApiKeyService apiKeyService,
            @Nullable WsHub wsHub,
            @Nullable SessionStore<Session> sessionStore,
            boolean oidcEnabled,
            String issuerUri,
            String clientId,
            String clientSecret,
            Duration refreshInterval,
            @Nullable HttpClient http,
            JsonMapper jsonMapper,
            LongSupplier clockMillis) {
        this.orgClaimsParser = Objects.requireNonNull(orgClaimsParser, "orgClaimsParser");
        this.rolesFinder = Objects.requireNonNull(rolesFinder, "rolesFinder");
        this.users = Objects.requireNonNull(users, "users");
        this.tenants = Objects.requireNonNull(tenants, "tenants");
        this.apiKeyService = Objects.requireNonNull(apiKeyService, "apiKeyService");
        this.wsHub = wsHub;
        this.sessionStore = sessionStore;
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.refreshIntervalMs = refreshInterval != null ? refreshInterval.toMillis() : 0L;

        boolean canRefresh = oidcEnabled
                && this.refreshIntervalMs > 0L
                && issuerUri != null && !issuerUri.isBlank()
                && clientId != null && !clientId.isBlank()
                && clientSecret != null && !clientSecret.isBlank()
                && http != null;
        this.enabled = canRefresh;
        this.expectedIssuer = BearerJwtClientValidator.normalizeIssuer(issuerUri);
        this.tokenUrl = canRefresh
                ? this.expectedIssuer + "/protocol/openid-connect/token"
                : null;
        this.clientBasicAuth = canRefresh ? basicAuth(clientId.trim(), clientSecret.trim()) : null;
        this.http = canRefresh ? http : null;

        this.lockStripes = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            this.lockStripes[i] = new ReentrantLock();
        }
    }

    @PreDestroy
    void close() {
        if (http != null) {
            http.close();
        }
    }

    /**
     * Atomically clears authentication, active-tenant, and flash session attributes and destroys
     * the HTTP session under the same per-session stripe lock used by {@link #refreshIfDue}.
     *
     * <p>Security invariants:
     * <ul>
     *   <li>Holding the stripe lock guarantees an in-flight {@link #refreshIfDue} cannot commit
     *       a refreshed {@link Authentication} back into the session after {@code POST /logout}.</li>
     *   <li>Setting {@code maxInactiveInterval = Duration.ZERO} and deleting the session from
     *       {@link SessionStore} forces {@code ProxyAwareCookieSessionStrategy} to emit an expired
     *       {@code SESSION=; Max-Age=0} cookie and prevents session-ID reuse / fixation or flash
     *       attribute leakage if another user signs in on the same browser.</li>
     * </ul>
     */
    @Override
    public @Nullable MutableHttpResponse<?> logout(HttpRequest<?> request) {
        SessionForRequest.find(request).ifPresent(session -> {
            ReentrantLock lock = stripeFor(session.getId());
            lock.lock();
            try {
                session.remove(SecurityFilter.AUTHENTICATION);
                session.remove(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID);
                session.remove(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG);
                session.remove(SESSION_FLASH_KEY);
                session.remove(SESSION_ERROR_KEY);
                session.setMaxInactiveInterval(Duration.ZERO);
                if (sessionStore != null) {
                    sessionStore.deleteSession(session.getId());
                }
            } finally {
                lock.unlock();
            }
        });
        request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
        return null;
    }

    /**
     * Marks all existing browser OIDC sessions for {@code subject} as immediately due for a
     * back-channel Keycloak organization/group revalidation (ignoring the normal
     * {@code org-refresh-interval} cooldown). Until a clean refresh completes for this mark,
     * {@link #isForcedRevalidationPending(Authentication)} returns {@code true} so sensitive
     * operations such as personal API-key creation fail closed even if Keycloak is temporarily
     * unreachable or the session has no refresh token.
     */
    public void forceRevalidationForSubject(@Nullable String subject) {
        if (subject == null || subject.isBlank()) {
            return;
        }
        long now = clockMillis.getAsLong();
        pruneMarksIfNeeded(forcedRevalidateBySubject, now);
        forcedRevalidateBySubject.put(subject, new SubjectMark(subjectMarkSeq.incrementAndGet(), now));
    }

    /**
     * Marks all existing browser OIDC sessions holding {@code subject} (issued at or before now)
     * for immediate invalidation on their next HTTP request or WebSocket revalidation. Used when
     * verified-email account relinking supersedes {@code subject} with a new OIDC subject so a
     * stale browser tab probing {@code /api/session} is cleanly signed out instead of triggering a
     * reverse relink back to the superseded subject.
     */
    public void invalidateSessionsForSubject(@Nullable String subject) {
        if (subject == null || subject.isBlank()) {
            return;
        }
        long now = clockMillis.getAsLong();
        pruneMarksIfNeeded(invalidatedBeforeBySubject, now);
        invalidatedBeforeBySubject.put(subject, new SubjectMark(subjectMarkSeq.incrementAndGet(), now));
    }

    /**
     * Returns {@code true} when {@code auth} has an unresolved forced revalidation or subject
     * invalidation mark:
     * <ul>
     *   <li>For browser OIDC sessions: returns {@code true} until a clean Keycloak refresh
     *       completes for the mark (including during transient Keycloak backoff or when the
     *       session has no refresh token).</li>
     *   <li>For stateless {@link BearerJwtAuthentication} callers: fails closed when the JWT's
     *       {@code iat} is missing or not strictly later (in whole RFC 7519 epoch seconds) than
     *       the subject's latest forced-revalidation/invalidation mark, preventing a pre-revocation
     *       access token from minting a long-lived replacement API key.</li>
     * </ul>
     */
    public boolean isForcedRevalidationPending(@Nullable Authentication auth) {
        if (auth == null || auth instanceof ApiKeyAuthentication) {
            return false;
        }
        String sub = stringAttr(auth.getAttributes(), "sub");
        if (sub == null) {
            return false;
        }
        SubjectMark inv = invalidatedBeforeBySubject.get(sub);
        SubjectMark forced = forcedRevalidateBySubject.get(sub);
        if (inv == null && forced == null) {
            return false;
        }
        if (auth instanceof BearerJwtAuthentication bearer) {
            long latestMarkMs = Math.max(
                    inv != null ? inv.markedAtMs() : Long.MIN_VALUE,
                    forced != null ? forced.markedAtMs() : Long.MIN_VALUE);
            var issuedAt = bearer.getIssuedAt();
            if (issuedAt == null) {
                return true;
            }
            // JWT `iat` has 1-second granularity (truncated to whole epoch seconds): require an
            // issued-at second strictly after the mark second so tokens issued before or during
            // the revocation second cannot mint replacement API keys.
            return issuedAt.getEpochSecond() <= Math.floorDiv(latestMarkMs, 1000L);
        }
        if (inv != null && isMarkUnresolved(auth, inv)) {
            return true;
        }
        return forced != null && isMarkUnresolved(auth, forced);
    }

    /**
     * Checks whether the browser OIDC session is due for an organization/group claim refresh and,
     * if so, refreshes via Keycloak's token endpoint without holding the session lock during I/O.
     *
     * <p>If the session has an unresolved subject-invalidation mark — or an unresolved forced
     * revalidation mark while back-channel refresh is unavailable (disabled or no refresh token) —
     * the session is invalidated immediately so the user must re-authenticate via Keycloak.
     */
    public RefreshOutcome refreshIfDue(HttpRequest<?> request, Authentication auth) {
        if (auth == null
                || auth instanceof ApiKeyAuthentication
                || auth instanceof BearerJwtAuthentication) {
            return new RefreshOutcome.Current(auth);
        }
        if (isSessionInvalidatedBySubjectMark(auth)) {
            return invalidateRequestSession(request, auth);
        }
        String initialRefreshToken = stringAttr(
                auth.getAttributes(), KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN);
        if (!enabled || initialRefreshToken == null) {
            if (isForcedRevalidationPending(auth)) {
                return invalidateRequestSession(request, auth);
            }
            return new RefreshOutcome.Current(auth);
        }
        long now = clockMillis.getAsLong();
        if (!isDue(auth, now)) {
            return new RefreshOutcome.Current(auth);
        }
        var sessionOpt = SessionForRequest.find(request);
        if (sessionOpt.isEmpty()) {
            return new RefreshOutcome.Current(auth);
        }
        var outcome = refreshSessionIfDue(request, sessionOpt.get());
        return switch (outcome) {
            case InternalRefreshOutcome.Current c -> new RefreshOutcome.Current(c.authentication());
            case InternalRefreshOutcome.Invalidated ignored -> new RefreshOutcome.Invalidated();
        };
    }

    private RefreshOutcome invalidateRequestSession(HttpRequest<?> request, Authentication auth) {
        var sessionOpt = SessionForRequest.find(request);
        if (sessionOpt.isPresent()) {
            var outcome = commitInvalidation(request, sessionOpt.get(), auth);
            return switch (outcome) {
                case InternalRefreshOutcome.Current c -> new RefreshOutcome.Current(c.authentication());
                case InternalRefreshOutcome.Invalidated ignored -> new RefreshOutcome.Invalidated();
            };
        }
        request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
        return new RefreshOutcome.Invalidated();
    }

    /**
     * Revalidates a live browser WebSocket's underlying HTTP session, subject identity, and
     * Keycloak organization membership IN PLACE so healthy sockets (including active WebRTC calls)
     * can extend their lease without dropping, while hidden tabs whose user logged out, switched
     * account on the same session, or was removed from the organization are disconnected promptly.
     */
    public RevalidationResult revalidateSessionForTenant(@Nullable String sessionId,
                                                         long tenantId,
                                                         @Nullable String expectedSubject) {
        if (sessionStore == null || sessionId == null || sessionId.isBlank()) {
            return RevalidationResult.INVALID;
        }
        Session session;
        try {
            session = sessionStore.findSession(sessionId).join().orElse(null);
        } catch (RuntimeException ex) {
            log.warn("Could not look up HTTP session {} during WS revalidation: {}", sessionId, ex.getMessage());
            return RevalidationResult.TRANSIENT_ERROR;
        }
        if (session == null || session.isExpired()) {
            return RevalidationResult.INVALID;
        }

        Authentication currentAuth;
        ReentrantLock lock = stripeFor(sessionId);
        lock.lock();
        try {
            if (session.isExpired()) {
                return RevalidationResult.INVALID;
            }
            currentAuth = session.get(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        } finally {
            lock.unlock();
        }
        if (currentAuth == null) {
            return RevalidationResult.INVALID;
        }
        if (expectedSubject != null && !expectedSubject.isBlank()) {
            String sessionSub = stringAttr(currentAuth.getAttributes(), "sub");
            if (!expectedSubject.equals(sessionSub)) {
                return RevalidationResult.INVALID;
            }
        }
        if (isSessionInvalidatedBySubjectMark(currentAuth)) {
            commitInvalidation(null, session, currentAuth);
            return RevalidationResult.INVALID;
        }

        boolean canRefresh = enabled
                && !(currentAuth instanceof ApiKeyAuthentication)
                && !(currentAuth instanceof BearerJwtAuthentication)
                && stringAttr(currentAuth.getAttributes(), KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN) != null;
        if (canRefresh) {
            if (isDue(currentAuth, clockMillis.getAsLong())) {
                var outcome = refreshSessionIfDue(null, session);
                if (outcome instanceof InternalRefreshOutcome.Invalidated) {
                    return RevalidationResult.INVALID;
                }
                var cur = (InternalRefreshOutcome.Current) outcome;
                if (cur.transientFailure()) {
                    return RevalidationResult.TRANSIENT_ERROR;
                }
                currentAuth = cur.authentication();
            } else if (Boolean.TRUE.equals(currentAuth.getAttributes().get(ATTR_ORG_REFRESH_FAILED))
                    || isForcedRevalidationPending(currentAuth)) {
                // Previous refresh hit a transient error and is still in its 30s backoff window
                // (or a forced revalidation is still pending): never grant a full lease on stale
                // org claims until a refresh actually succeeds.
                return RevalidationResult.TRANSIENT_ERROR;
            }
            if (expectedSubject != null && !expectedSubject.isBlank()) {
                String refreshedSub = stringAttr(currentAuth.getAttributes(), "sub");
                if (!expectedSubject.equals(refreshedSub)) {
                    return RevalidationResult.INVALID;
                }
            }
        } else if (isForcedRevalidationPending(currentAuth)) {
            // Session has no refresh token (or back-channel refresh is disabled) and a forced
            // revalidation was requested: invalidate so the user must re-authenticate via Keycloak.
            commitInvalidation(null, session, currentAuth);
            return RevalidationResult.INVALID;
        }

        Tenant tenant;
        try {
            tenant = tenants.findById(tenantId).orElse(null);
        } catch (RuntimeException ex) {
            log.warn("Could not load tenant {} during WS revalidation: {}", tenantId, ex.getMessage());
            return RevalidationResult.TRANSIENT_ERROR;
        }
        if (tenant == null || !tenant.active()) {
            return RevalidationResult.INVALID;
        }
        if (!enabled || Tenant.DEFAULT_KEYCLOAK_ORG_ID.equals(tenant.keycloakOrgId())) {
            return RevalidationResult.VALID;
        }
        List<KeycloakOrgMembership> orgs =
                KeycloakOpenIdAuthenticationMapper.organizationsOf(currentAuth, orgClaimsParser);
        for (KeycloakOrgMembership m : orgs) {
            if (tenant.keycloakOrgId().equals(m.keycloakOrgId())) {
                return RevalidationResult.VALID;
            }
        }
        return RevalidationResult.INVALID;
    }

    private InternalRefreshOutcome refreshSessionIfDue(@Nullable HttpRequest<?> request, Session session) {
        String sessionId = session.getId();

        Authentication expectedAuth;
        String refreshToken;
        long checkNow;
        ReentrantLock lock = stripeFor(sessionId);
        lock.lock();
        try {
            if (session.isExpired()) {
                if (request != null) {
                    request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
                }
                return new InternalRefreshOutcome.Invalidated();
            }
            Authentication currentInSession =
                    session.get(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
            if (currentInSession == null) {
                // Logout already cleared the session authentication — never resurrect it.
                if (request != null) {
                    request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
                }
                return new InternalRefreshOutcome.Invalidated();
            }
            if (isSessionInvalidatedBySubjectMark(currentInSession)) {
                expectedAuth = currentInSession;
                refreshToken = null;
                checkNow = 0L;
            } else {
                checkNow = clockMillis.getAsLong();
                if (!isDue(currentInSession, checkNow)) {
                    if (request != null) {
                        request.setAttribute(SecurityFilter.AUTHENTICATION, currentInSession);
                    }
                    return new InternalRefreshOutcome.Current(currentInSession, false);
                }
                refreshToken = stringAttr(
                        currentInSession.getAttributes(), KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN);
                if (refreshToken == null) {
                    if (isForcedRevalidationPending(currentInSession)) {
                        expectedAuth = currentInSession;
                        checkNow = 0L;
                    } else {
                        if (request != null) {
                            request.setAttribute(SecurityFilter.AUTHENTICATION, currentInSession);
                        }
                        return new InternalRefreshOutcome.Current(currentInSession, false);
                    }
                } else {
                    if (!inFlightSessions.add(sessionId)) {
                        // Another tab of this session is already refreshing; avoid stampeding Keycloak.
                        // Mark transientFailure=true so WS revalidation retries shortly once the in-flight
                        // refresh commits rather than extending a full lease on pre-refresh claims.
                        if (request != null) {
                            request.setAttribute(SecurityFilter.AUTHENTICATION, currentInSession);
                        }
                        return new InternalRefreshOutcome.Current(currentInSession, true);
                    }
                    expectedAuth = currentInSession;
                }
            }
        } finally {
            lock.unlock();
        }
        if (refreshToken == null) {
            return commitInvalidation(request, session, expectedAuth);
        }

        try {
            return executeRefresh(request, session, expectedAuth, refreshToken, checkNow);
        } finally {
            inFlightSessions.remove(sessionId);
        }
    }

    private InternalRefreshOutcome executeRefresh(@Nullable HttpRequest<?> request,
                                                  Session session,
                                                  Authentication expectedAuth,
                                                  String refreshToken,
                                                  long now) {
        // Capture any active forced-revalidation mark BEFORE calling Keycloak so a concurrent
        // revokeCredentials() issued while the token HTTP round-trip is in flight is not swallowed.
        long forcedSeqBeforeCall = currentForcedSeq(stringAttr(expectedAuth.getAttributes(), "sub"));
        String form = "grant_type=refresh_token&refresh_token="
                + URLEncoder.encode(refreshToken, StandardCharsets.UTF_8);
        var httpReq = java.net.http.HttpRequest.newBuilder(URI.create(Objects.requireNonNull(tokenUrl)))
                .timeout(HTTP_TIMEOUT)
                .header("Authorization", Objects.requireNonNull(clientBasicAuth))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = Objects.requireNonNull(http).send(
                    httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return commitTransientBackoff(request, session, expectedAuth, now);
        } catch (IOException | RuntimeException ex) {
            log.warn("Transient failure refreshing OIDC org memberships for {}: {}",
                    expectedAuth.getName(), ex.getMessage());
            return commitTransientBackoff(request, session, expectedAuth, now);
        }

        int status = response.statusCode();
        if (status == 400 || status == 401) {
            Map<String, Object> errBody = parseJsonMap(response.body());
            String errCode = errBody != null && errBody.get("error") instanceof String s ? s : "";
            if ("invalid_grant".equals(errCode) || "invalid_token".equals(errCode)) {
                log.info("OIDC refresh rejected ({} {}) for {}; invalidating session",
                        status, errCode, expectedAuth.getName());
                return commitInvalidation(request, session, expectedAuth);
            }
            if ("invalid_client".equals(errCode) || "unauthorized_client".equals(errCode) || status == 401) {
                log.error("Keycloak client authentication failed during OIDC refresh (HTTP {} {}) — "
                        + "check KEYCLOAK_CLIENT_SECRET; keeping active sessions alive and backing off.",
                        status, errCode);
                return commitTransientBackoff(request, session, expectedAuth, now);
            }
            log.warn("Unexpected OIDC refresh client error ({} {}) for {}; backing off",
                    status, errCode, expectedAuth.getName());
            return commitTransientBackoff(request, session, expectedAuth, now);
        }

        if (status < 200 || status >= 300) {
            log.warn("Keycloak token refresh returned HTTP {} for {}; backing off", status, expectedAuth.getName());
            return commitTransientBackoff(request, session, expectedAuth, now);
        }

        Map<String, Object> tokenBody = parseJsonMap(response.body());
        if (tokenBody == null) {
            log.warn("Keycloak token refresh returned empty/non-JSON body for {}; backing off", expectedAuth.getName());
            return commitTransientBackoff(request, session, expectedAuth, now);
        }

        String accessToken = stringVal(tokenBody.get("access_token"));
        String idToken = stringVal(tokenBody.get("id_token"));
        String rotatedRefresh = stringVal(tokenBody.get("refresh_token"));

        Map<String, Object> idClaims = parseJwtClaims(idToken);
        Map<String, Object> accessClaims = parseJwtClaims(accessToken);
        if (idClaims == null && accessClaims == null) {
            log.warn("Keycloak token refresh response carried no parseable JWT tokens for {}; backing off",
                    expectedAuth.getName());
            return commitTransientBackoff(request, session, expectedAuth, now);
        }

        // OIDC Core §12.2: at least one refreshed token must carry `sub`, and every present `sub`
        // MUST match the authenticated session's subject.
        String expectedSub = stringAttr(expectedAuth.getAttributes(), "sub");
        String idSub = stringAttr(idClaims, "sub");
        String accessSub = stringAttr(accessClaims, "sub");
        if (expectedSub == null
                || (idSub == null && accessSub == null)
                || (idSub != null && !expectedSub.equals(idSub))
                || (accessSub != null && !expectedSub.equals(accessSub))) {
            log.error("OIDC refresh subject mismatch/missing for {} (expected {}, id_token {}, access_token {}); backing off",
                    expectedAuth.getName(), expectedSub, idSub, accessSub);
            return commitTransientBackoff(request, session, expectedAuth, now);
        }

        // Defense-in-depth (OIDC Core §12.2): verify refreshed ID token (and access token if `iss`
        // is present) carries the exact configured Keycloak issuer URI (trailing-slash normalized).
        if (expectedIssuer != null) {
            String idIss = BearerJwtClientValidator.normalizeIssuer(stringAttr(idClaims, "iss"));
            String accessIss = BearerJwtClientValidator.normalizeIssuer(stringAttr(accessClaims, "iss"));
            if ((idClaims != null && !expectedIssuer.equals(idIss))
                    || (accessIss != null && !expectedIssuer.equals(accessIss))) {
                log.error("OIDC refresh issuer mismatch for {} (expected {}, id_token {}, access_token {}); backing off",
                        expectedAuth.getName(), expectedIssuer, idIss, accessIss);
                return commitTransientBackoff(request, session, expectedAuth, now);
            }
        }

        // Parse org claims distinguishing cleanly empty from malformed/misconfigured claims.
        KeycloakOrgClaimsParser.ParseResult idOrgResult = idClaims != null
                ? orgClaimsParser.parseDetailed(idClaims)
                : new KeycloakOrgClaimsParser.ParseResult(List.of(), false);
        KeycloakOrgClaimsParser.ParseResult accessOrgResult = accessClaims != null
                ? orgClaimsParser.parseDetailed(accessClaims)
                : new KeycloakOrgClaimsParser.ParseResult(List.of(), false);

        List<KeycloakOrgMembership> freshOrgs;
        boolean orgClaimsMalformed;
        if (!idOrgResult.memberships().isEmpty()) {
            freshOrgs = idOrgResult.memberships();
            orgClaimsMalformed = idOrgResult.malformed();
        } else if (!accessOrgResult.memberships().isEmpty()) {
            freshOrgs = accessOrgResult.memberships();
            orgClaimsMalformed = accessOrgResult.malformed();
        } else {
            freshOrgs = List.of();
            orgClaimsMalformed = idOrgResult.malformed() || accessOrgResult.malformed();
        }

        var mergedRoles = new LinkedHashSet<String>();
        mergedRoles.add(KeycloakRolesFinder.ROLE_USER);
        if (idClaims != null) {
            mergedRoles.addAll(rolesFinder.resolveRoles(idClaims));
        }
        if (accessClaims != null) {
            mergedRoles.addAll(rolesFinder.resolveRoles(accessClaims));
        }

        Set<String> freshOrgIds = orgIdSet(freshOrgs);

        // Perform DB lookups and dropped-org revocation OUTSIDE the session stripe lock.
        // If revocation hits any transient failure, schedule a 30s retry timestamp instead of
        // advancing lastRefreshAt to `now`, so revocation is never permanently lost.
        boolean revocationComplete = true;
        if (!orgClaimsMalformed) {
            revocationComplete = revokeDroppedOrganizationResources(expectedSub, freshOrgIds);
        } else {
            log.warn("Skipping API key / WS revocation on refresh for {} because organization claim was malformed",
                    expectedAuth.getName());
        }

        // Check whether the session's current active tenant was dropped (DB read outside the lock).
        Long activeTenantIdSnapshot = session.get(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID, Long.class)
                .orElse(null);
        boolean activeTenantDropped = false;
        if (!orgClaimsMalformed && activeTenantIdSnapshot != null) {
            try {
                var activeTenant = tenants.findById(activeTenantIdSnapshot);
                activeTenantDropped = activeTenant.isEmpty()
                        || !freshOrgIds.contains(activeTenant.get().keycloakOrgId());
            } catch (RuntimeException ex) {
                log.warn("Could not verify active tenant {} during refresh: {}",
                        activeTenantIdSnapshot, ex.getMessage());
                revocationComplete = false;
            }
        }

        long nextLastRefreshAt = revocationComplete
                ? now
                : now - Math.max(0L, refreshIntervalMs - TRANSIENT_ERROR_BACKOFF_MS);

        var updatedAttrs = new HashMap<String, Object>(expectedAuth.getAttributes());
        syncProfileClaims(updatedAttrs, idClaims, accessClaims);
        updatedAttrs.put("sub", expectedSub);
        updatedAttrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_ORGANIZATIONS, freshOrgs);
        updatedAttrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT, nextLastRefreshAt);
        if (revocationComplete) {
            updatedAttrs.remove(ATTR_ORG_REFRESH_FAILED);
            updatedAttrs.put(ATTR_LAST_CLEAN_ORG_REFRESH_AT, now);
            updatedAttrs.remove(ATTR_FORCED_BACKOFF_SEQ);
            updatedAttrs.remove(ATTR_FORCED_BACKOFF_UNTIL);
            if (forcedSeqBeforeCall > 0L) {
                updatedAttrs.put(ATTR_FORCED_REVALIDATION_SEQ, forcedSeqBeforeCall);
            }
        } else {
            updatedAttrs.put(ATTR_ORG_REFRESH_FAILED, Boolean.TRUE);
            if (forcedSeqBeforeCall > 0L) {
                updatedAttrs.put(ATTR_FORCED_BACKOFF_SEQ, forcedSeqBeforeCall);
                updatedAttrs.put(ATTR_FORCED_BACKOFF_UNTIL, now + TRANSIENT_ERROR_BACKOFF_MS);
            }
        }
        if (rotatedRefresh != null) {
            updatedAttrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_REFRESH_TOKEN, rotatedRefresh);
        }
        if (idToken != null) {
            updatedAttrs.put("openIdToken", idToken);
        }
        Object expiresInObj = tokenBody.get("expires_in");
        if (expiresInObj instanceof Number n && n.longValue() > 0) {
            updatedAttrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_ACCESS_EXPIRES_AT, now + n.longValue() * 1000L);
        }

        Authentication refreshed = Authentication.build(
                expectedAuth.getName(), new ArrayList<>(mergedRoles), updatedAttrs);

        // Atomically commit refreshed authentication ONLY if session was not logged out or replaced.
        ReentrantLock lock = stripeFor(session.getId());
        lock.lock();
        try {
            if (session.isExpired()) {
                if (request != null) {
                    request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
                }
                return new InternalRefreshOutcome.Invalidated();
            }
            Authentication currentInSession =
                    session.get(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
            if (currentInSession == null) {
                if (request != null) {
                    request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
                }
                return new InternalRefreshOutcome.Invalidated();
            }
            if (currentInSession != expectedAuth) {
                if (request != null) {
                    request.setAttribute(SecurityFilter.AUTHENTICATION, currentInSession);
                }
                return new InternalRefreshOutcome.Current(currentInSession, false);
            }
            session.put(SecurityFilter.AUTHENTICATION, refreshed);
            if (request != null) {
                request.setAttribute(SecurityFilter.AUTHENTICATION, refreshed);
            }
            if (activeTenantDropped
                    && Objects.equals(activeTenantIdSnapshot,
                    session.get(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID, Long.class).orElse(null))) {
                session.remove(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID);
                session.remove(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG);
            }
        } finally {
            lock.unlock();
        }
        return new InternalRefreshOutcome.Current(refreshed, false);
    }

    private InternalRefreshOutcome commitTransientBackoff(@Nullable HttpRequest<?> request,
                                                          Session session,
                                                          Authentication expectedAuth,
                                                          long now) {
        long backoffTimestamp = now - Math.max(0L, refreshIntervalMs - TRANSIENT_ERROR_BACKOFF_MS);
        var updatedAttrs = new HashMap<String, Object>(expectedAuth.getAttributes());
        // Preserve the last clean refresh timestamp before overwriting ATTR_LAST_ORG_REFRESH_AT so
        // unresolved forced-revalidation checks keep failing closed across transient backoff windows.
        if (!updatedAttrs.containsKey(ATTR_LAST_CLEAN_ORG_REFRESH_AT)) {
            long priorClean = lastCleanRefreshAt(expectedAuth);
            if (priorClean != Long.MIN_VALUE) {
                updatedAttrs.put(ATTR_LAST_CLEAN_ORG_REFRESH_AT, priorClean);
            }
        }
        updatedAttrs.put(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT, backoffTimestamp);
        updatedAttrs.put(ATTR_ORG_REFRESH_FAILED, Boolean.TRUE);
        long activeForcedSeq = currentForcedSeq(stringAttr(expectedAuth.getAttributes(), "sub"));
        if (activeForcedSeq > 0L) {
            updatedAttrs.put(ATTR_FORCED_BACKOFF_SEQ, activeForcedSeq);
            updatedAttrs.put(ATTR_FORCED_BACKOFF_UNTIL, now + TRANSIENT_ERROR_BACKOFF_MS);
        }
        Authentication updated = Authentication.build(expectedAuth.getName(), expectedAuth.getRoles(), updatedAttrs);

        ReentrantLock lock = stripeFor(session.getId());
        lock.lock();
        try {
            if (session.isExpired()) {
                if (request != null) {
                    request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
                }
                return new InternalRefreshOutcome.Invalidated();
            }
            Authentication currentInSession =
                    session.get(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
            if (currentInSession == null) {
                if (request != null) {
                    request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
                }
                return new InternalRefreshOutcome.Invalidated();
            }
            if (currentInSession != expectedAuth) {
                if (request != null) {
                    request.setAttribute(SecurityFilter.AUTHENTICATION, currentInSession);
                }
                return new InternalRefreshOutcome.Current(currentInSession, false);
            }
            session.put(SecurityFilter.AUTHENTICATION, updated);
            if (request != null) {
                request.setAttribute(SecurityFilter.AUTHENTICATION, updated);
            }
            return new InternalRefreshOutcome.Current(updated, true);
        } finally {
            lock.unlock();
        }
    }

    private InternalRefreshOutcome commitInvalidation(@Nullable HttpRequest<?> request,
                                                      Session session,
                                                      Authentication expectedAuth) {
        boolean invalidatedThisAuth = false;
        ReentrantLock lock = stripeFor(session.getId());
        lock.lock();
        try {
            Authentication currentInSession =
                    session.get(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
            if (currentInSession != null && currentInSession != expectedAuth) {
                // Another user signed in on this session while refresh was in flight — do not nuke them.
                if (request != null) {
                    request.setAttribute(SecurityFilter.AUTHENTICATION, currentInSession);
                }
                return new InternalRefreshOutcome.Current(currentInSession, false);
            }
            invalidatedThisAuth = true;
            session.remove(SecurityFilter.AUTHENTICATION);
            session.remove(TenantResolutionFilter.SESSION_ACTIVE_TENANT_ID);
            session.remove(TenantResolutionFilter.SESSION_ACTIVE_TENANT_SLUG);
            session.remove(SESSION_FLASH_KEY);
            session.remove(SESSION_ERROR_KEY);
            session.setMaxInactiveInterval(Duration.ZERO);
            if (sessionStore != null) {
                sessionStore.deleteSession(session.getId());
            }
            if (request != null) {
                request.removeAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
            }
        } finally {
            lock.unlock();
        }

        if (invalidatedThisAuth && wsHub != null) {
            String subject = stringAttr(expectedAuth.getAttributes(), "sub");
            if (subject != null) {
                try {
                    for (User u : users.findAllBySubject(subject)) {
                        if (u.id() != null) {
                            wsHub.disconnectUser(u.id());
                        }
                    }
                } catch (RuntimeException ex) {
                    log.warn("Could not disconnect WebSockets on session invalidation for {}: {}",
                            expectedAuth.getName(), ex.getMessage());
                }
            }
        }
        return new InternalRefreshOutcome.Invalidated();
    }

    /**
     * Revokes personal API keys and disconnects open WebSockets for every persisted tenant user row
     * whose organization is absent from {@code freshOrgIds}. Exempts ONLY the literal unmigrated
     * V22 placeholder {@link Tenant#DEFAULT_KEYCLOAK_ORG_ID} ({@code "default"}).
     *
     * @return {@code true} if all checks and revocations succeeded, or {@code false} if any
     *         transient error occurred and the caller should schedule a retry.
     */
    private boolean revokeDroppedOrganizationResources(String subject, Set<String> freshOrgIds) {
        List<User> subjectUsers;
        try {
            subjectUsers = users.findAllBySubject(subject);
        } catch (RuntimeException ex) {
            log.warn("Failed to load user rows for subject {} during org revocation check: {}",
                    subject, ex.getMessage());
            return false;
        }

        boolean allSucceeded = true;
        for (User u : subjectUsers) {
            if (u.id() == null || u.tenantId() == null) {
                continue;
            }
            Tenant tenant;
            try {
                tenant = tenants.findById(u.tenantId()).orElse(null);
            } catch (RuntimeException ex) {
                log.warn("Failed to load tenant {} during org revocation check: {}",
                        u.tenantId(), ex.getMessage());
                allSucceeded = false;
                continue;
            }
            if (tenant == null) {
                continue;
            }
            String orgId = tenant.keycloakOrgId();
            // Exempt ONLY the unmigrated literal V22 placeholder ("default"), never real org UUIDs.
            if (Tenant.DEFAULT_KEYCLOAK_ORG_ID.equals(orgId)) {
                continue;
            }
            if (!freshOrgIds.contains(orgId)) {
                long tenantId = u.tenantId();
                long userId = u.id();
                try {
                    apiKeyService.revokeAllForUser(tenantId, userId);
                } catch (RuntimeException ex) {
                    log.warn("Failed to revoke API keys for user {} in removed tenant {}: {}",
                            userId, tenantId, ex.getMessage());
                    allSucceeded = false;
                }
                if (wsHub != null) {
                    try {
                        wsHub.disconnectUser(userId);
                    } catch (RuntimeException ex) {
                        log.warn("Failed to disconnect WebSockets for user {} in removed tenant {}: {}",
                                userId, tenantId, ex.getMessage());
                        allSucceeded = false;
                    }
                }
            }
        }
        return allSucceeded;
    }

    private ReentrantLock stripeFor(String sessionId) {
        return lockStripes[Math.floorMod(sessionId.hashCode(), LOCK_STRIPES)];
    }

    private boolean isDue(Authentication auth, long now) {
        if (isForcedRevalidationDue(auth, now)) {
            return true;
        }
        Object lastObj = auth.getAttributes().get(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT);
        if (!(lastObj instanceof Number n)) {
            return true;
        }
        return (now - n.longValue()) >= refreshIntervalMs;
    }

    private boolean isForcedRevalidationDue(Authentication auth, long now) {
        String sub = stringAttr(auth.getAttributes(), "sub");
        if (sub == null) {
            return false;
        }
        SubjectMark mark = forcedRevalidateBySubject.get(sub);
        if (mark == null || !isMarkUnresolved(auth, mark)) {
            return false;
        }
        long backoffSeq = longAttr(auth.getAttributes(), ATTR_FORCED_BACKOFF_SEQ, 0L);
        long backoffUntil = longAttr(auth.getAttributes(), ATTR_FORCED_BACKOFF_UNTIL, 0L);
        return backoffSeq < mark.seq() || now >= backoffUntil;
    }

    private boolean isSessionInvalidatedBySubjectMark(Authentication auth) {
        String sub = stringAttr(auth.getAttributes(), "sub");
        if (sub == null) {
            return false;
        }
        SubjectMark inv = invalidatedBeforeBySubject.get(sub);
        return inv != null && isMarkUnresolved(auth, inv);
    }

    private boolean isMarkUnresolved(Authentication auth, SubjectMark mark) {
        long ackedSeq = longAttr(auth.getAttributes(), ATTR_FORCED_REVALIDATION_SEQ, 0L);
        if (ackedSeq >= mark.seq()) {
            return false;
        }
        return lastCleanRefreshAt(auth) <= mark.markedAtMs();
    }

    private long currentForcedSeq(@Nullable String subject) {
        if (subject == null) {
            return 0L;
        }
        SubjectMark mark = forcedRevalidateBySubject.get(subject);
        return mark != null ? mark.seq() : 0L;
    }

    private static long lastCleanRefreshAt(Authentication auth) {
        Map<String, Object> attrs = auth.getAttributes();
        if (attrs == null) {
            return Long.MIN_VALUE;
        }
        Object cleanObj = attrs.get(ATTR_LAST_CLEAN_ORG_REFRESH_AT);
        if (cleanObj instanceof Number n) {
            return n.longValue();
        }
        if (!Boolean.TRUE.equals(attrs.get(ATTR_ORG_REFRESH_FAILED))) {
            Object lastObj = attrs.get(KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT);
            if (lastObj instanceof Number n) {
                return n.longValue();
            }
        }
        return Long.MIN_VALUE;
    }

    private static long longAttr(@Nullable Map<String, Object> attrs, String key, long defaultValue) {
        if (attrs == null) {
            return defaultValue;
        }
        Object raw = attrs.get(key);
        return raw instanceof Number n ? n.longValue() : defaultValue;
    }

    private void pruneMarksIfNeeded(ConcurrentHashMap<String, SubjectMark> map, long now) {
        if (map.size() < MAX_SUBJECT_MARKS) {
            return;
        }
        long maxAgeMs = Math.max(refreshIntervalMs * 2L, Duration.ofHours(1).toMillis());
        long cutoff = now - maxAgeMs;
        map.entrySet().removeIf(e -> e.getValue().markedAtMs() < cutoff);
    }

    private static Set<String> orgIdSet(List<KeycloakOrgMembership> orgs) {
        Set<String> ids = new HashSet<>(orgs.size());
        for (KeycloakOrgMembership m : orgs) {
            ids.add(m.keycloakOrgId());
        }
        return ids;
    }

    /**
     * Synchronizes profile claims from refreshed tokens (preferring ID token over access token)
     * and clears claims such as {@code chat_max_upload_bytes} or {@code zoneinfo} if removed in Keycloak.
     */
    private static void syncProfileClaims(Map<String, Object> target,
                                          @Nullable Map<String, Object> idClaims,
                                          @Nullable Map<String, Object> accessClaims) {
        for (String key : PROFILE_CLAIMS) {
            Object val = idClaims != null && idClaims.get(key) != null
                    ? idClaims.get(key)
                    : (accessClaims != null ? accessClaims.get(key) : null);
            if (val != null) {
                target.put(key, val);
            } else if ("chat_max_upload_bytes".equals(key) || "zoneinfo".equals(key)) {
                target.remove(key);
            }
        }
    }

    private static @Nullable Map<String, Object> parseJwtClaims(@Nullable String jwt) {
        if (jwt == null || jwt.isBlank()) {
            return null;
        }
        try {
            return JWTParser.parse(jwt).getJWTClaimsSet().getClaims();
        } catch (Exception ignored) {
            return null;
        }
    }

    private @Nullable Map<String, Object> parseJsonMap(@Nullable String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(body, JSON_MAP);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static @Nullable String stringAttr(@Nullable Map<String, Object> attrs, String key) {
        if (attrs == null) {
            return null;
        }
        return stringVal(attrs.get(key));
    }

    private static @Nullable String stringVal(@Nullable Object raw) {
        if (!(raw instanceof String s)) {
            return null;
        }
        String trimmed = s.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String basicAuth(String clientId, String clientSecret) {
        String credentials = URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + ":" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }
}
