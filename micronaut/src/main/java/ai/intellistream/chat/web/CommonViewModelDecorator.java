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
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.AssetService;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import io.micronaut.views.ModelAndView;
import io.micronaut.views.model.ViewModelProcessor;
import jakarta.inject.Singleton;

import java.util.HashMap;
import java.util.Map;

/**
 * Decorates every rendered Thymeleaf view model with shared asset, branding, call-capability,
 * and dev-tools attributes (Micronaut equivalent of Spring's {@code BrandingModelAdvice},
 * {@code CallModelAdvice}, {@code DevToolsModelAdvice}, and {@code @assetService} lookup).
 */
@Singleton
public class CommonViewModelDecorator implements ViewModelProcessor<Map<String, Object>, HttpRequest<?>> {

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
    }
}
