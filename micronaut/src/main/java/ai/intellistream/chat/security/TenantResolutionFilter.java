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

import ai.intellistream.chat.config.TrustedProxyHttpHostResolver;
import ai.intellistream.chat.config.TrustedProxyPolicy;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.service.TenantService;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ServerFilter;
import io.micronaut.http.filter.ServerFilterPhase;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.errors.PriorToLoginPersistence;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.session.Session;
import io.micronaut.session.http.SessionForRequest;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;

/**
 * Resolves the active customer workspace ({@link TenantContext}) for every authenticated request,
 * attaching it at {@link TenantContext#REQUEST_ATTR}.
 *
 * <p><b>Explicit security filter chain order:</b>
 * <ol>
 *   <li>{@link SecurityFilter} ({@code ServerFilterPhase.SECURITY}) — populates {@code Authentication}</li>
 *   <li><b>{@code TenantResolutionFilter}</b> ({@code SECURITY.after() - 5}) — resolves &amp; attaches {@link TenantContext}</li>
 *   <li>{@code SuspensionEnforcementFilter} ({@code SECURITY.after()}) — blocks banned users per-tenant</li>
 *   <li>{@link CsrfProtectionFilter} ({@code SECURITY.after() + 10}) — rejects bogus-Bearer+cookie and enforces CSRF</li>
 * </ol>
 *
 * <p><b>Security invariants:</b>
 * <ul>
 *   <li>Every client-supplied tenant selector ({@code X-Tenant} header, {@code ?tenant=} query param,
 *       or custom-domain {@code Host}/{@code X-Forwarded-Host}) is ALWAYS intersected against the
 *       caller's cryptographically verified Keycloak organization memberships (or pinned API-key
 *       tenant). Untrusted headers or hosts can narrow a choice among authorized orgs, never grant access.</li>
 *   <li>Bogus {@code Authorization: Bearer} requests that fell back to a cookie session are skipped
 *       without mutating session state or triggering OIDC refresh; {@link CsrfProtectionFilter} rejects
 *       them with {@code 401} immediately after.</li>
 *   <li>{@link ApiKeyAuthentication}: strictly pinned to {@code apiKeyAuth.getTenantId()};
 *       conflicting {@code X-Tenant} (or {@code ?tenant=} on {@code /ws}) returns {@code 403 tenant_mismatch};
 *       never grants {@code tenantAdmin}.</li>
 *   <li>{@link BearerJwtAuthentication}: resolves from JWT {@code organization} claims using
 *       {@code X-Tenant} (or {@code ?tenant=} on {@code /ws}) -&gt; custom domain host match -&gt;
 *       single-org auto-select; otherwise fails closed ({@code 400 tenant_required},
 *       {@code 403 no_organization}, or {@code 403 tenant_access_denied}).</li>
 *   <li>Browser OIDC session: runs {@link OidcSessionRefreshService#refreshIfDue}, resolves
 *       available tenants, auto-selects when 1 org, redirects to {@code /no-workspace} (0 orgs)
 *       or {@code /workspaces} (2+ orgs unselected, preserving prior URI), enforces stale-tab
 *       {@code X-Tenant} guard ({@code 409 tenant_switched}), and enforces {@code /admin/**}
 *       requires {@code ctx.tenantAdmin()}.</li>
 * </ul>
 */
@ServerFilter("/**")
public final class TenantResolutionFilter implements Ordered {

    public static final String SESSION_ACTIVE_TENANT_ID = "ichat.activeTenantId";
    public static final String SESSION_ACTIVE_TENANT_SLUG = "ichat.activeTenantSlug";
    public static final String ATTR_FILTER_APPLIED = "ichat.tenant.filterApplied";
    public static final String HEADER_TENANT = "X-Tenant";
    public static final String QUERY_TENANT = "tenant";

    private static final URI NO_WORKSPACE_URI = URI.create("/no-workspace");
    private static final URI WORKSPACES_URI = URI.create("/workspaces");
    private static final URI LOGIN_URI = URI.create("/oauth2/authorization/keycloak");
    private static final Pattern SECRET_API_PATH =
            Pattern.compile("^/api/secrets/[^/]+/(status|open)$");

    private final TenantService tenantService;
    private final KeycloakOrgClaimsParser orgClaimsParser;
    private final OidcSessionRefreshService oidcSessionRefreshService;
    private final HttpServerConfiguration serverConfiguration;
    private final TrustedProxyPolicy trustedProxyPolicy;
    private final @Nullable PriorToLoginPersistence<HttpRequest<?>, MutableHttpResponse<?>> priorToLoginPersistence;
    private final ExecutorService blockingExecutor;

    public TenantResolutionFilter(
            TenantService tenantService,
            KeycloakOrgClaimsParser orgClaimsParser,
            OidcSessionRefreshService oidcSessionRefreshService,
            HttpServerConfiguration serverConfiguration,
            @Nullable PriorToLoginPersistence<?, ?> priorToLoginPersistence,
            ExecutorService blockingExecutor) {
        this(tenantService, orgClaimsParser, oidcSessionRefreshService, serverConfiguration,
                TrustedProxyPolicy.defaults(), priorToLoginPersistence, blockingExecutor);
    }

    @Inject
    @SuppressWarnings("unchecked")
    public TenantResolutionFilter(
            TenantService tenantService,
            KeycloakOrgClaimsParser orgClaimsParser,
            OidcSessionRefreshService oidcSessionRefreshService,
            HttpServerConfiguration serverConfiguration,
            TrustedProxyPolicy trustedProxyPolicy,
            @Nullable PriorToLoginPersistence<?, ?> priorToLoginPersistence,
            @Named(TaskExecutors.BLOCKING) ExecutorService blockingExecutor) {
        this.tenantService = tenantService;
        this.orgClaimsParser = orgClaimsParser;
        this.oidcSessionRefreshService = oidcSessionRefreshService;
        this.serverConfiguration = serverConfiguration;
        this.trustedProxyPolicy = Objects.requireNonNull(trustedProxyPolicy, "trustedProxyPolicy");
        this.priorToLoginPersistence = (PriorToLoginPersistence<HttpRequest<?>, MutableHttpResponse<?>>) priorToLoginPersistence;
        this.blockingExecutor = blockingExecutor;
    }

    @Override
    public int getOrder() {
        return ServerFilterPhase.SECURITY.after() - 5;
    }

    @RequestFilter
    public @Nullable CompletableFuture<@Nullable HttpResponse<?>> resolveTenant(HttpRequest<?> request) {
        String path = request.getPath();
        if (isAlwaysSkippedPath(path)) {
            request.setAttribute(ATTR_FILTER_APPLIED, Boolean.TRUE);
            return null;
        }
        var auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        if (auth == null) {
            request.setAttribute(ATTR_FILTER_APPLIED, Boolean.TRUE);
            return null;
        }
        // If a bogus Bearer Authorization header fell back to a cookie session, do not mutate
        // session state or run OIDC refresh; CsrfProtectionFilter rejects it with 401 right after.
        if (CsrfProtectionFilter.hasBearerAuthorization(request)
                && !(auth instanceof ApiKeyAuthentication)
                && !(auth instanceof BearerJwtAuthentication)) {
            request.setAttribute(ATTR_FILTER_APPLIED, Boolean.TRUE);
            return null;
        }
        return CompletableFuture.supplyAsync(() -> {
            request.setAttribute(ATTR_FILTER_APPLIED, Boolean.TRUE);
            return resolveBlocking(request, auth, path);
        }, blockingExecutor);
    }

    @Nullable HttpResponse<?> resolveBlocking(HttpRequest<?> request, Authentication auth, String path) {
        boolean optionalTenant = isOptionalTenantPath(path);
        HttpResponse<?> failure;
        if (auth instanceof ApiKeyAuthentication apiKeyAuth) {
            failure = resolveApiKey(request, apiKeyAuth, path, optionalTenant);
        } else if (auth instanceof BearerJwtAuthentication bearerAuth) {
            failure = resolveBearerJwt(request, bearerAuth, path, optionalTenant);
        } else {
            failure = resolveBrowserSession(request, auth, path, optionalTenant);
        }
        if (failure != null) {
            return failure;
        }
        if (isAdminPath(path)) {
            var ctx = request.getAttribute(TenantContext.REQUEST_ATTR, TenantContext.class).orElse(null);
            var effectiveAuth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(auth);
            if (ctx == null || !ctx.tenantAdmin() || effectiveAuth instanceof ApiKeyAuthentication) {
                return jsonError(HttpStatus.FORBIDDEN, "forbidden", "Workspace admin access required.");
            }
        }
        return null;
    }

    private @Nullable HttpResponse<?> resolveApiKey(HttpRequest<?> request,
                                                    ApiKeyAuthentication apiKeyAuth,
                                                    String path,
                                                    boolean optionalTenant) {
        String requestedSlug = requestedTenantSlug(request, path);
        if (requestedSlug != null && !requestedSlug.equalsIgnoreCase(apiKeyAuth.getTenantSlug())) {
            return jsonError(HttpStatus.FORBIDDEN, "tenant_mismatch",
                    "Personal API key is bound to workspace '" + apiKeyAuth.getTenantSlug() + "'.");
        }
        Optional<Tenant> tenantOpt = tenantService.findById(apiKeyAuth.getTenantId());
        if (tenantOpt.isEmpty() || !tenantOpt.get().active()) {
            if (optionalTenant) {
                return null;
            }
            return jsonError(HttpStatus.FORBIDDEN, "tenant_disabled", "Workspace is disabled or unavailable.");
        }
        Tenant tenant = tenantOpt.get();
        long tenantId = tenant.id() != null ? tenant.id() : apiKeyAuth.getTenantId();
        var summary = new TenantSummary(tenantId, tenant.slug(), tenant.keycloakOrgId(), tenant.name(), false);
        var ctx = new TenantContext(tenantId, tenant.slug(), tenant.keycloakOrgId(), tenant.name(),
                false, List.of(summary));
        request.setAttribute(TenantContext.REQUEST_ATTR, ctx);
        return null;
    }

    private @Nullable HttpResponse<?> resolveBearerJwt(HttpRequest<?> request,
                                                       BearerJwtAuthentication bearerAuth,
                                                       String path,
                                                       boolean optionalTenant) {
        List<TenantSummary> available = tenantService.resolveAvailableTenants(
                bearerAuth.getOrganizations(), orgClaimsParser);
        if (available.isEmpty()) {
            if (optionalTenant) {
                return null;
            }
            return jsonError(HttpStatus.FORBIDDEN, "no_organization",
                    "Your account does not belong to any active workspace organization.");
        }

        TenantSummary selected = null;
        String requestedSlug = requestedTenantSlug(request, path);
        if (requestedSlug != null) {
            selected = findBySlug(available, requestedSlug);
            if (selected == null) {
                return jsonError(HttpStatus.FORBIDDEN, "tenant_access_denied",
                        "You do not have access to the requested workspace.");
            }
        } else {
            Optional<Tenant> domainTenant = findTenantByRequestHost(request);
            if (domainTenant.isPresent()) {
                selected = findById(available, domainTenant.get().id());
                if (selected == null) {
                    if (optionalTenant) {
                        return null;
                    }
                    return jsonError(HttpStatus.FORBIDDEN, "tenant_access_denied",
                            "You do not have access to this workspace domain.");
                }
            } else if (available.size() == 1) {
                selected = available.getFirst();
            } else {
                if (optionalTenant) {
                    return null;
                }
                return jsonError(HttpStatus.BAD_REQUEST, "tenant_required",
                        "Multiple workspaces available; specify the X-Tenant header.");
            }
        }

        attachContext(request, selected, available);
        return null;
    }

    private @Nullable HttpResponse<?> resolveBrowserSession(HttpRequest<?> request,
                                                            Authentication initialAuth,
                                                            String path,
                                                            boolean optionalTenant) {
        var refreshOutcome = oidcSessionRefreshService.refreshIfDue(request, initialAuth);
        if (refreshOutcome instanceof OidcSessionRefreshService.RefreshOutcome.Invalidated) {
            if (optionalTenant && !path.endsWith("/sign-in")) {
                return null;
            }
            if (isBrowserHtmlGet(request, path)) {
                MutableHttpResponse<?> redirect = HttpResponse.seeOther(LOGIN_URI)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store");
                saveOriginalUri(request, redirect);
                return redirect;
            }
            return jsonError(HttpStatus.UNAUTHORIZED, "session_expired",
                    "Your session has expired. Please sign in again.");
        }

        Authentication auth = ((OidcSessionRefreshService.RefreshOutcome.Current) refreshOutcome).authentication();
        List<KeycloakOrgMembership> memberships =
                KeycloakOpenIdAuthenticationMapper.organizationsOf(auth, orgClaimsParser);
        List<TenantSummary> available = tenantService.resolveAvailableTenants(memberships, orgClaimsParser);
        Session session = SessionForRequest.find(request).orElse(null);

        if (available.isEmpty()) {
            clearActiveTenant(session);
            if (optionalTenant) {
                return null;
            }
            if (isBrowserHtmlGet(request, path)) {
                return HttpResponse.seeOther(NO_WORKSPACE_URI)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store");
            }
            return jsonError(HttpStatus.FORBIDDEN, "no_organization",
                    "Your account does not belong to any active workspace organization.");
        }

        TenantSummary selected;
        if (available.size() == 1) {
            selected = available.getFirst();
            persistActiveTenant(session, selected);
        } else {
            selected = resolveSessionActiveTenant(session, available);
            if (selected == null) {
                // If no active tenant is selected yet, allow custom tenant domain host to auto-select.
                Optional<Tenant> domainTenant = findTenantByRequestHost(request);
                if (domainTenant.isPresent()) {
                    selected = findById(available, domainTenant.get().id());
                    if (selected != null) {
                        persistActiveTenant(session, selected);
                    }
                }
            }
            if (selected == null) {
                clearActiveTenant(session);
                if (optionalTenant) {
                    return null;
                }
                if (isBrowserHtmlGet(request, path)) {
                    MutableHttpResponse<?> redirect = HttpResponse.seeOther(WORKSPACES_URI)
                            .header(HttpHeaders.CACHE_CONTROL, "no-store");
                    saveOriginalUri(request, redirect);
                    return redirect;
                }
                return jsonError(HttpStatus.BAD_REQUEST, "tenant_required",
                        "Select an active workspace before calling this endpoint.");
            }
        }

        // Cross-tab stale-tab guard: reject mutations/reads from a browser tab whose X-Tenant
        // header (or /ws ?tenant=) still points to a previous workspace after another tab switched.
        if (!optionalTenant) {
            String presentedSlug = requestedTenantSlug(request, path);
            if (presentedSlug != null && !presentedSlug.equalsIgnoreCase(selected.slug())) {
                return HttpResponse.status(HttpStatus.CONFLICT)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .contentType(MediaType.APPLICATION_JSON_TYPE)
                        .body(Map.of(
                                "code", "tenant_switched",
                                "activeTenant", selected.slug(),
                                "error", "Active workspace changed to '" + selected.slug() + "'; please reload."));
            }
        }

        attachContext(request, selected, available);
        return null;
    }

    private void saveOriginalUri(HttpRequest<?> request, MutableHttpResponse<?> response) {
        if (priorToLoginPersistence != null) {
            priorToLoginPersistence.onUnauthorized(request, response);
        }
    }

    private Optional<Tenant> findTenantByRequestHost(HttpRequest<?> request) {
        // Host/X-Forwarded-Host is only a hint; callers always intersect the returned Tenant with
        // the caller's verified Keycloak org list (available) before selecting it.
        var originOpt = TrustedProxyHttpHostResolver.resolveRequestOrigin(
                request, serverConfiguration.getHostResolution(), trustedProxyPolicy);
        if (originOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            String host = URI.create(originOpt.get()).getHost();
            if (host == null || host.isBlank()) {
                return Optional.empty();
            }
            return tenantService.findByDomain(host);
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    private static @Nullable TenantSummary resolveSessionActiveTenant(@Nullable Session session,
                                                                      List<TenantSummary> available) {
        if (session == null) {
            return null;
        }
        Long activeId = session.get(SESSION_ACTIVE_TENANT_ID, Long.class).orElse(null);
        if (activeId != null) {
            TenantSummary byId = findById(available, activeId);
            if (byId != null) {
                // Only sync slug if it drifted while activeId remained unchanged (avoids reverting
                // a concurrent workspace switch in another tab).
                String currentSlug = session.get(SESSION_ACTIVE_TENANT_SLUG, String.class).orElse(null);
                if (!byId.slug().equals(currentSlug)
                        && activeId.equals(session.get(SESSION_ACTIVE_TENANT_ID, Long.class).orElse(null))) {
                    session.put(SESSION_ACTIVE_TENANT_SLUG, byId.slug());
                }
                return byId;
            }
        }
        String activeSlug = session.get(SESSION_ACTIVE_TENANT_SLUG, String.class).orElse(null);
        if (activeSlug != null && !activeSlug.isBlank()) {
            TenantSummary bySlug = findBySlug(available, activeSlug);
            if (bySlug != null) {
                persistActiveTenant(session, bySlug);
                return bySlug;
            }
        }
        return null;
    }

    public static void persistActiveTenant(@Nullable Session session, TenantSummary selected) {
        if (session == null || selected == null) {
            return;
        }
        Long currentId = session.get(SESSION_ACTIVE_TENANT_ID, Long.class).orElse(null);
        String currentSlug = session.get(SESSION_ACTIVE_TENANT_SLUG, String.class).orElse(null);
        if (currentId == null || currentId != selected.tenantId()) {
            session.put(SESSION_ACTIVE_TENANT_ID, selected.tenantId());
        }
        if (!selected.slug().equals(currentSlug)) {
            session.put(SESSION_ACTIVE_TENANT_SLUG, selected.slug());
        }
    }

    public static void clearActiveTenant(@Nullable Session session) {
        if (session == null) {
            return;
        }
        if (session.contains(SESSION_ACTIVE_TENANT_ID)) {
            session.remove(SESSION_ACTIVE_TENANT_ID);
        }
        if (session.contains(SESSION_ACTIVE_TENANT_SLUG)) {
            session.remove(SESSION_ACTIVE_TENANT_SLUG);
        }
    }

    private static void attachContext(HttpRequest<?> request,
                                      TenantSummary selected,
                                      List<TenantSummary> available) {
        var ctx = new TenantContext(
                selected.tenantId(),
                selected.slug(),
                selected.keycloakOrgId(),
                selected.name(),
                selected.tenantAdmin(),
                available);
        request.setAttribute(TenantContext.REQUEST_ATTR, ctx);
    }

    private static @Nullable TenantSummary findBySlug(List<TenantSummary> available, String slug) {
        for (TenantSummary t : available) {
            if (t.slug().equalsIgnoreCase(slug)) {
                return t;
            }
        }
        return null;
    }

    private static @Nullable TenantSummary findById(List<TenantSummary> available, @Nullable Long id) {
        if (id == null) {
            return null;
        }
        for (TenantSummary t : available) {
            if (t.tenantId() == id) {
                return t;
            }
        }
        return null;
    }

    private static @Nullable String requestedTenantSlug(HttpRequest<?> request, String path) {
        String header = request.getHeaders().get(HEADER_TENANT);
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        if (isWsPath(path) || isAdminPath(path)) {
            String queryTenant = request.getParameters().get(QUERY_TENANT);
            if (queryTenant != null && !queryTenant.isBlank()) {
                return queryTenant.trim();
            }
        }
        return null;
    }

    private static HttpResponse<?> jsonError(HttpStatus status, String code, String error) {
        return HttpResponse.status(status)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .body(Map.of("code", code, "error", error, "message", error));
    }

    static boolean isAlwaysSkippedPath(@Nullable String path) {
        if (path == null) {
            return false;
        }
        return path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/img/")
                || path.startsWith("/fonts/")
                || path.startsWith("/webjars/")
                || path.startsWith("/favicon")
                || path.equals("/actuator/health")
                || path.startsWith("/actuator/health/")
                || path.equals("/login")
                || path.startsWith("/login/")
                || path.startsWith("/oauth2/")
                || path.equals("/logout")
                || path.equals("/api-docs")
                || path.startsWith("/api-docs/")
                || path.equals("/openapi.yaml");
    }

    static boolean isOptionalTenantPath(@Nullable String path) {
        if (path == null) {
            return false;
        }
        return path.equals("/")
                || path.equals("/workspaces")
                || path.equals("/workspaces/switch")
                || path.equals("/no-workspace")
                || path.equals("/api/session")
                || path.equals("/s")
                || path.startsWith("/s/")
                || path.equals("/branding/logo")
                || path.startsWith("/branding/logo/")
                || path.equals("/error")
                || SECRET_API_PATH.matcher(path).matches();
    }

    static boolean isAdminPath(@Nullable String path) {
        return path != null && (path.equals("/admin") || path.startsWith("/admin/"));
    }

    private static boolean isWsPath(@Nullable String path) {
        return path != null && (path.equals("/ws") || path.startsWith("/ws/"));
    }

    private static boolean isProgrammaticPath(@Nullable String path) {
        if (path == null) {
            return true;
        }
        return path.equals("/api") || path.startsWith("/api/")
                || path.equals("/mcp") || path.startsWith("/mcp/")
                || path.equals("/ws") || path.startsWith("/ws/");
    }

    private static boolean isBrowserHtmlGet(HttpRequest<?> request, String path) {
        if (request.getMethod() != HttpMethod.GET || isProgrammaticPath(path)) {
            return false;
        }
        return request.getHeaders().accept().stream()
                .anyMatch(mt -> MediaType.TEXT_HTML.equalsIgnoreCase(mt.getName()));
    }
}
