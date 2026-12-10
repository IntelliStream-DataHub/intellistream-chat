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

import ai.intellistream.chat.service.AppSettingsService;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/**
 * Exposes the admin-editable branding (title + logo URL) to every Thymeleaf template via
 * {@code ${appTitle}}, {@code ${appLogoUrl}}, {@code ${appHasCustomLogo}} and
 * {@code ${appFaviconUrl}} model attributes.
 *
 * <p>Scoped strictly to MVC view controllers so REST API endpoints pay zero model-attribute
 * overhead, and populates all four attributes from a single {@link AppSettingsService#current()}
 * lookup.
 */
@ControllerAdvice(assignableTypes = {
        HomeController.class,
        AdminController.class,
        ProfileController.class,
        FilesController.class,
        SavedController.class,
        SearchPageController.class,
        SecretSharePageController.class,
        ApiDocsController.class
})
public class BrandingModelAdvice {

    private final AppSettingsService settings;

    public BrandingModelAdvice(AppSettingsService settings) {
        this.settings = settings;
    }

    @ModelAttribute
    public void addBranding(Model model) {
        var s = settings.current();
        var customLogo = s.hasCustomLogo();
        var customUrl = customLogo ? "/branding/logo?v=" + s.logoVersion() : null;
        model.addAttribute("appTitle", s.getTitle());
        model.addAttribute("appLogoUrl", customLogo ? customUrl : "/img/logo.svg");
        model.addAttribute("appHasCustomLogo", customLogo);
        // The bundled default logo is animated and detailed — tabs get a static,
        // 16px-optimised variant instead. Versioned with ?v=1 so StaticAssetCacheConfig marks it
        // immutable and favicon-alert.js pulsing never triggers 304 churn.
        model.addAttribute("appFaviconUrl", customLogo ? customUrl : "/img/favicon.svg?v=1");
    }
}
