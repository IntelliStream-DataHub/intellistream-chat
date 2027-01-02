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
import ai.intellistream.chat.security.CsrfProtectionFilter;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.AssetService;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import io.micronaut.session.Session;
import io.micronaut.session.http.HttpSessionFilter;
import io.micronaut.views.ModelAndView;
import io.micronaut.views.model.ViewModelProcessor;
import jakarta.inject.Singleton;

import java.util.HashMap;
import java.util.Map;

/**
 * Decorates every rendered Thymeleaf view model with shared asset, branding, call-capability,
 * dev-tools, CSRF token, workspace-admin flag, query {@code param} map, and one-shot session flash
 * attributes.
 */
@Singleton
public class CommonViewModelDecorator implements ViewModelProcessor<Map<String, Object>, HttpRequest<?>> {

    public static final String SESSION_FLASH_KEY = "ichat.flash";
    public static final String SESSION_ERROR_KEY = "ichat.error";

    private final AssetService assetService;
    private final AppSettingsService settings;
    private final CallProperties callProperties;
    private final boolean devToolsEnabled;

    public CommonViewModelDecorator(AssetService assetService,
                                    AppSettingsService settings,
                                    CallProperties callProperties,
                                    @Value("${ichat.dev-tools.enabled:false}") boolean devToolsEnabled) {
        this.assetService = assetService;
        this.settings = settings;
        this.callProperties = callProperties;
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
        var s = settings.current();
        boolean customLogo = s.hasCustomLogo();
        String customUrl = customLogo ? "/branding/logo?v=" + s.logoVersion() : null;
        model.putIfAbsent("appTitle", s.title());
        model.putIfAbsent("appLogoUrl", customLogo ? customUrl : "/img/logo.svg");
        model.putIfAbsent("appHasCustomLogo", customLogo);
        model.putIfAbsent("appFaviconUrl", customLogo ? customUrl : "/img/favicon.svg?v=1");
        model.putIfAbsent("callsAvailable", callProperties.isConfigured());
        model.putIfAbsent("callsVideo", callProperties.isConfigured() && callProperties.isVideo());
        model.putIfAbsent("devToolsEnabled", devToolsEnabled);

        // Live workspace-admin authority for sec:authorize="hasRole('ADMIN')"
        Authentication auth = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class).orElse(null);
        model.putIfAbsent("isWorkspaceAdmin", CurrentUser.isWorkspaceAdmin(auth));

        // Synchronized CSRF token (absent on /s/**, /api-docs, etc. where CsrfProtectionFilter skips it)
        String csrfToken = request.getAttribute(CsrfProtectionFilter.ATTR_CSRF_TOKEN, String.class).orElse(null);
        if (csrfToken != null && !csrfToken.isBlank()) {
            model.putIfAbsent("_csrf", new CsrfProtectionFilter.CsrfTokenView(
                    csrfToken, CsrfProtectionFilter.HEADER_NAME, CsrfProtectionFilter.FORM_PARAM_NAME));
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
}
