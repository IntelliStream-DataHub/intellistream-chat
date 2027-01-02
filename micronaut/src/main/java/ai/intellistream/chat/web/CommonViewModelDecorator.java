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

import ai.intellistream.chat.calls.CallProperties;
import ai.intellistream.chat.config.TrustedProxyHttpHostResolver;
import ai.intellistream.chat.domain.AppSettings;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.security.CsrfProtectionFilter;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.TenantSummary;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.AssetService;
import ai.intellistream.chat.service.TenantService;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.session.Session;
import io.micronaut.session.http.HttpSessionFilter;
import io.micronaut.views.ModelAndView;
import io.micronaut.views.model.ViewModelProcessor;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decorates every rendered Thymeleaf view model with shared asset, per-tenant branding, tenant
 * switcher context, call-capability, dev-tools, CSRF token, workspace-admin flag, query
 * {@code param} map, and one-shot session flash attributes.
 */
@Singleton
public class CommonViewModelDecorator implements ViewModelProcessor<Map<String, Object>, HttpRequest<?>> {

    public static final String SESSION_FLASH_KEY = "ichat.flash";
    public static final String SESSION_ERROR_KEY = "ichat.error";

    private final AssetService assetService;
    private final AppSettingsService settings;
    private final TenantService tenantService;
    private final CallProperties callProperties;
    private final HttpServerConfiguration serverConfiguration;
    private final boolean devToolsEnabled;

    public CommonViewModelDecorator(AssetService assetService,
                                    AppSettingsService settings,
                                    TenantService tenantService,
                                    CallProperties callProperties,
                                    HttpServerConfiguration serverConfiguration,
                                    @Value("${ichat.dev-tools.enabled:false}") boolean devToolsEnabled) {
        this.assetService = assetService;
        this.settings = settings;
        this.tenantService = tenantService;
        this.callProperties = callProperties;
        this.serverConfiguration = serverConfiguration;
        this.devToolsEnabled = devToolsEnabled;
    }

    @Override
    public void process(HttpRequest<?> request, ModelAndView<Map<String, Object>> modelAndView) {
        Map<String, Object> model = modelAndView.getModel().orElse(null);
        if (model == null) {
            model = new HashMap<>();
            modelAndView.setModel(model);
        } else if (!(model instanceof HashMap<?, ?>)) {
            model = new HashMap<>(model);
            modelAndView.setModel(model);
        }
        model.putIfAbsent("assetService", assetService);

        Authentication auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        TenantContext tenant = request.getAttribute(TenantContext.REQUEST_ATTR, TenantContext.class).orElse(null);

        if (!model.containsKey("tenant")) {
            model.put("tenant", tenant);
        }
        if (!model.containsKey("tenantSlug")) {
            model.put("tenantSlug", tenant != null ? tenant.slug() : null);
        }
        if (!model.containsKey("tenantName")) {
            model.put("tenantName", tenant != null ? tenant.name() : null);
        }
        boolean workspaceAdmin = CurrentUser.isWorkspaceAdmin(auth, tenant);
        model.putIfAbsent("tenantAdmin", workspaceAdmin);
        model.putIfAbsent("isWorkspaceAdmin", workspaceAdmin);

        List<TenantSummary> contextAvailable = tenant != null ? tenant.availableTenants() : List.of();
        model.putIfAbsent("availableTenants", contextAvailable);
        Object availObj = model.get("availableTenants");
        boolean multi = availObj instanceof Collection<?> c && c.size() > 1;
        model.putIfAbsent("hasMultipleTenants", multi);

        Long brandingTenantId = null;
        String brandingSlug = null;
        if (tenant != null) {
            brandingTenantId = tenant.tenantId();
            brandingSlug = tenant.slug();
        } else {
            var domainTenant = resolveTenantByHost(request, serverConfiguration, tenantService);
            if (domainTenant.isPresent() && domainTenant.get().id() != null) {
                brandingTenantId = domainTenant.get().id();
                brandingSlug = domainTenant.get().slug();
            }
        }

        if (brandingTenantId != null && brandingSlug != null) {
            var s = settings.current(brandingTenantId);
            boolean customLogo = s.hasCustomLogo();
            String customUrl = customLogo ? "/branding/logo/" + brandingSlug + "?v=" + s.logoVersion() : null;
            model.putIfAbsent("appTitle", s.title());
            model.putIfAbsent("appLogoUrl", customLogo ? customUrl : "/img/logo.svg");
            model.putIfAbsent("appHasCustomLogo", customLogo);
            model.putIfAbsent("appFaviconUrl", customLogo ? customUrl : "/img/favicon.svg?v=1");
            if (!model.containsKey("brandingLogoUrl")) {
                model.put("brandingLogoUrl", customUrl);
            }
        } else {
            model.putIfAbsent("appTitle", AppSettings.DEFAULT_TITLE);
            model.putIfAbsent("appLogoUrl", "/img/logo.svg");
            model.putIfAbsent("appHasCustomLogo", false);
            model.putIfAbsent("appFaviconUrl", "/img/favicon.svg?v=1");
            if (!model.containsKey("brandingLogoUrl")) {
                model.put("brandingLogoUrl", null);
            }
        }

        model.putIfAbsent("callsAvailable", callProperties.isConfigured());
        model.putIfAbsent("callsVideo", callProperties.isConfigured() && callProperties.isVideo());
        model.putIfAbsent("devToolsEnabled", devToolsEnabled);

        // Synchronized CSRF token (absent on /s/**, /api-docs, etc. where CsrfProtectionFilter skips it)
        String csrfToken = request.getAttribute(CsrfProtectionFilter.ATTR_CSRF_TOKEN, String.class).orElse(null);
        if (csrfToken != null && !csrfToken.isBlank()) {
            model.putIfAbsent("_csrf", new CsrfProtectionFilter.CsrfTokenView(
                    csrfToken, CsrfProtectionFilter.HEADER_NAME, CsrfProtectionFilter.FORM_PARAM_NAME));
            model.putIfAbsent("csrfToken", csrfToken);
        }

        // Servlet-compatible query parameter map for landing.html (${param.login[0]})
        model.putIfAbsent("param", request.getParameters().asMap());

        // Drain one-shot PRG flash attributes only when rendering the admin console so other open
        // tabs (or /search) never consume or display admin flash messages.
        if ("admin".equals(modelAndView.getView().orElse(null))) {
            var targetModel = model;
            request.getAttribute(HttpSessionFilter.SESSION_ATTRIBUTE, Session.class).ifPresent(session -> {
                session.get(SESSION_FLASH_KEY, String.class).ifPresent(v -> {
                    session.remove(SESSION_FLASH_KEY);
                    targetModel.putIfAbsent("flash", v);
                });
                session.get(SESSION_ERROR_KEY, String.class).ifPresent(v -> {
                    session.remove(SESSION_ERROR_KEY);
                    targetModel.putIfAbsent("error", v);
                });
            });
        }
    }

    static Optional<Tenant> resolveTenantByHost(HttpRequest<?> request,
                                                HttpServerConfiguration serverConfiguration,
                                                TenantService tenantService) {
        var originOpt = TrustedProxyHttpHostResolver.resolveRequestOrigin(
                request, serverConfiguration.getHostResolution());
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
}
