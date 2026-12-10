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

import ai.intellistream.chat.domain.AppSettings;
import ai.intellistream.chat.service.AppSettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.view.InternalResourceViewResolver;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

class ApiDocsControllerTest {

    @Test
    void servesRedocPageWithBrandingAndOpenApiYamlWithEtagAnd304() throws Exception {
        var settingsService = mock(AppSettingsService.class);
        var settings = AppSettings.copyOf(new AppSettings());
        settings.setTitle("Acme Chat");
        when(settingsService.current()).thenReturn(settings);

        var controller = new ApiDocsController(true);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new BrandingModelAdvice(settingsService))
                .setViewResolvers(new InternalResourceViewResolver("/templates/", ".html"))
                .build();

        // Guard against forgetting ApiDocsController in @ControllerAdvice(assignableTypes = ...).
        var advice = BrandingModelAdvice.class.getAnnotation(ControllerAdvice.class);
        assertThat(advice).isNotNull();
        assertThat(advice.assignableTypes()).contains(ApiDocsController.class);

        mvc.perform(get("/api-docs"))
                .andExpect(status().isOk())
                .andExpect(view().name("api-docs"))
                .andExpect(model().attribute("appTitle", "Acme Chat"))
                .andExpect(model().attribute("appLogoUrl", "/img/logo.svg"))
                .andExpect(model().attribute("appFaviconUrl", "/img/favicon.svg?v=1"))
                .andExpect(model().attribute("appHasCustomLogo", false));

        var res = mvc.perform(get("/openapi.yaml"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/yaml;charset=UTF-8"))
                .andExpect(header().exists("ETag"))
                .andExpect(header().string("Cache-Control", "max-age=300, public"))
                .andReturn();

        var yaml = res.getResponse().getContentAsString();
        assertThat(yaml)
                .startsWith("openapi: 3.1.0")
                .contains("/mcp:")
                .contains("/api/profile/api-keys:")
                .contains("/api/channels/{id}/messages:")
                .contains("/api/conversations/{id}/messages:")
                .contains("ApiKeyAuth:")
                .contains("KeycloakJwt:")
                .contains("SessionCookie:");

        // 304 must retain ETag and Cache-Control per RFC 9110 §15.4.5.
        var etag = res.getResponse().getHeader("ETag");
        mvc.perform(get("/openapi.yaml").header("If-None-Match", etag))
                .andExpect(status().isNotModified())
                .andExpect(header().string("ETag", etag))
                .andExpect(header().string("Cache-Control", "max-age=300, public"));

        // OpenAPI tooling sending text/yaml, application/x-yaml, or text/plain must not get 406.
        for (var accept : new String[]{"text/yaml", "application/x-yaml", "text/plain"}) {
            mvc.perform(get("/openapi.yaml").header("Accept", accept))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("application/yaml;charset=UTF-8"));
        }
    }

    @Test
    void disabledFlagReturns404ForBothRoutes() throws Exception {
        var controller = new ApiDocsController(false);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api-docs"))
                .andExpect(status().isNotFound())
                .andExpect(result -> assertThat(result.getResponse().getErrorMessage()).isNull());
        mvc.perform(get("/openapi.yaml")).andExpect(status().isNotFound());
    }

    @Test
    void standaloneRedoclySiteHasNoTelemetryOrExternalCdnRequests() throws Exception {
        var docsApi = Path.of("docs/api.html");
        assertThat(docsApi).exists();
        var html = Files.readString(docsApi);
        assertThat(html)
                .contains("IntelliStream Chat")
                .contains("\"disableTelemetry\":true")
                .contains("t?(0,B.jsx)(`span`,{children:`Redocly`}):null")
                .doesNotContain("\"disableTelemetry\":false")
                .doesNotContain("otel.cloud.redocly.com")
                .doesNotContain("cdn.redoc.ly")
                .doesNotContain("cdn.redocly.com")
                .doesNotContain("fonts.googleapis.com");

        assertThat(Path.of("src/main/resources/static/js/vendor/redoc.standalone.js")).exists();
    }
}
