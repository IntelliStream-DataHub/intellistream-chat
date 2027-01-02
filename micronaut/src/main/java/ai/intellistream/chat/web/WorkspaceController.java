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

package ai.intellistream.chat.web;

import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.KeycloakOpenIdAuthenticationMapper;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.SameOriginPriorToLoginPersistence;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.TenantResolutionFilter;
import ai.intellistream.chat.security.TenantSummary;
import ai.intellistream.chat.service.TenantService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.errors.PriorToLoginPersistence;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.session.Session;
import io.micronaut.views.ModelAndView;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.HashMap;
import java.util.List;

/**
 * Multi-tenant workspace picker ({@code GET /workspaces}), active-workspace switcher
 * ({@code POST /workspaces/switch}), and 0-organization empty state ({@code GET /no-workspace}).
 *
 * <p><strong>Reachability when suspended:</strong> Both {@code SuspensionEnforcementFilter} and
 * {@link #workspaces} intentionally keep {@code /workspaces} reachable even when the user is
 * suspended in their currently selected organization, so they can switch to another organization
 * where they remain active rather than being trapped behind a workspace-local ban.
 */
@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class WorkspaceController {

    private static final URI CHANNELS_URI = URI.create("/channels");
    private static final URI WORKSPACES_URI = URI.create("/workspaces");
    private static final URI NO_WORKSPACE_URI = URI.create("/no-workspace");

    private final TenantService tenantService;
    private final KeycloakOrgClaimsParser orgClaimsParser;
    private final CurrentUser currentUser;
    private final @Nullable PriorToLoginPersistence<HttpRequest<?>, MutableHttpResponse<?>> priorToLoginPersistence;

    @SuppressWarnings("unchecked")
    public WorkspaceController(
            TenantService tenantService,
            KeycloakOrgClaimsParser orgClaimsParser,
            CurrentUser currentUser,
            @Nullable PriorToLoginPersistence<?, ?> priorToLoginPersistence) {
        this.tenantService = tenantService;
        this.orgClaimsParser = orgClaimsParser;
        this.currentUser = currentUser;
        this.priorToLoginPersistence =
                (PriorToLoginPersistence<HttpRequest<?>, MutableHttpResponse<?>>) priorToLoginPersistence;
    }

    @Get("/workspaces")
    @Produces(MediaType.TEXT_HTML)
    public HttpResponse<?> workspaces(Authentication auth,
                                      @Nullable TenantContext tenant,
                                      HttpRequest<?> request,
                                      @Nullable Session session) {
        forbidApiKey(auth);
        var available = resolveAvailable(auth);
        if (available.isEmpty()) {
            TenantResolutionFilter.clearActiveTenant(session);
            return HttpResponse.seeOther(NO_WORKSPACE_URI)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        if (available.size() == 1) {
            var only = available.getFirst();
            TenantResolutionFilter.persistActiveTenant(session, only);
            return redirectAfterSelection(request, only);
        }

        var model = new HashMap<String, Object>();
        model.put("availableTenants", available);
        model.put("hasMultipleTenants", true);
        model.put("tenant", tenant);
        model.put("tenantSlug", tenant != null ? tenant.slug() : null);
        model.put("tenantName", tenant != null ? tenant.name() : null);
        model.put("tenantAdmin", tenant != null && tenant.tenantAdmin());
        if (tenant != null) {
            try {
                model.put("me", currentUser.resolve(auth, tenant));
            } catch (AccountSuspendedException | AccessDeniedException ignored) {
                // Keep /workspaces reachable when suspended in the current workspace so the user
                // can switch to another organization where they remain active.
            }
        }
        return HttpResponse.ok(new ModelAndView<>("workspaces", model))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Post("/workspaces/switch")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> switchWorkspace(@Nullable String tenant,
                                           Authentication auth,
                                           HttpRequest<?> request,
                                           @Nullable Session session) {
        forbidApiKey(auth);
        var available = resolveAvailable(auth);
        TenantSummary selected = findBySlug(available, tenant);
        if (selected == null) {
            throw new AccessDeniedException("You do not have access to the requested workspace.");
        }
        TenantResolutionFilter.persistActiveTenant(session, selected);
        return redirectAfterSelection(request, selected);
    }

    @Get("/no-workspace")
    @Produces(MediaType.TEXT_HTML)
    public HttpResponse<?> noWorkspace(Authentication auth,
                                       HttpRequest<?> request,
                                       @Nullable Session session) {
        forbidApiKey(auth);
        var available = resolveAvailable(auth);
        if (available.size() == 1) {
            var only = available.getFirst();
            TenantResolutionFilter.persistActiveTenant(session, only);
            return redirectAfterSelection(request, only);
        }
        if (available.size() > 1) {
            return HttpResponse.seeOther(WORKSPACES_URI)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        TenantResolutionFilter.clearActiveTenant(session);
        var model = new HashMap<String, Object>();
        model.put("availableTenants", List.of());
        model.put("hasMultipleTenants", false);
        Object emailAttr = auth.getAttributes().get("email");
        if (emailAttr instanceof String email && !email.isBlank()) {
            model.put("userEmail", email.trim());
        }
        return HttpResponse.ok(new ModelAndView<>("no-workspace", model))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    private HttpResponse<?> redirectAfterSelection(HttpRequest<?> request, TenantSummary selected) {
        MutableHttpResponse<?> response = HttpResponse.seeOther(CHANNELS_URI)
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (priorToLoginPersistence != null) {
            priorToLoginPersistence.getOriginalUri(request, response).ifPresent(uri -> {
                String safe = safePostSwitchTarget(uri, selected);
                if (safe != null) {
                    response.getHeaders().set(HttpHeaders.LOCATION, safe);
                }
            });
        }
        return response;
    }

    /**
     * Validates a saved post-login URI before redirecting after workspace selection:
     * <ul>
     *   <li>Enforces same-origin relative path via {@link SameOriginPriorToLoginPersistence}
     *       to block open redirects (cross-origin, scheme-relative {@code //}, or backslash tricks).</li>
     *   <li>Drops {@code /workspaces*} and {@code /no-workspace} to prevent redirect loops.</li>
     *   <li>Drops {@code /admin*} when the selected workspace does not grant {@code tenantAdmin}
     *       so switching from an admin org to a member org lands cleanly on {@code /channels}.</li>
     * </ul>
     */
    private static @Nullable String safePostSwitchTarget(URI uri, TenantSummary selected) {
        String safe = SameOriginPriorToLoginPersistence.sameOriginTarget(uri);
        if (safe == null) {
            return null;
        }
        String path = URI.create(safe).getPath();
        if (path == null
                || path.equals("/workspaces")
                || path.equals("/workspaces/switch")
                || path.equals("/no-workspace")) {
            return null;
        }
        if ((path.equals("/admin") || path.startsWith("/admin/")) && !selected.tenantAdmin()) {
            return null;
        }
        return safe;
    }

    private List<TenantSummary> resolveAvailable(Authentication auth) {
        var orgs = KeycloakOpenIdAuthenticationMapper.organizationsOf(auth, orgClaimsParser);
        return tenantService.resolveAvailableTenants(orgs, orgClaimsParser);
    }

    private static @Nullable TenantSummary findBySlug(List<TenantSummary> available, @Nullable String slug) {
        if (slug == null || slug.isBlank()) {
            return null;
        }
        String needle = slug.trim();
        for (TenantSummary t : available) {
            if (t.slug().equalsIgnoreCase(needle)) {
                return t;
            }
        }
        return null;
    }

    private static void forbidApiKey(Authentication auth) {
        if (auth instanceof ApiKeyAuthentication) {
            throw new AccessDeniedException("Personal API keys are bound to a single workspace.");
        }
    }
}
