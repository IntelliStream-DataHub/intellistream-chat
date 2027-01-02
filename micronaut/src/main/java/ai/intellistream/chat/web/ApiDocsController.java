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

import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.views.ModelAndView;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;

/**
 * Serves the interactive Redoc API reference ({@code GET /api-docs}) and the canonical OpenAPI 3.1
 * specification ({@code GET /openapi.yaml}).
 */
@Controller
@Secured(SecurityRule.IS_ANONYMOUS)
public class ApiDocsController {

    private static final MediaType APPLICATION_YAML =
            new MediaType("application/yaml;charset=utf-8");
    private static final String SPEC_CACHE_CONTROL = "public, max-age=300";

    private final boolean enabled;
    private final byte[] specBytes;
    private final String specEtag;

    public ApiDocsController(@Value("${ichat.api-docs.enabled:true}") boolean enabled) throws IOException {
        this.enabled = enabled;
        try (var in = ApiDocsController.class.getClassLoader().getResourceAsStream("openapi/openapi.yaml")) {
            if (in == null) {
                throw new IOException("Classpath resource openapi/openapi.yaml not found");
            }
            this.specBytes = in.readAllBytes();
        }
        this.specEtag = '"' + sha256Prefix(this.specBytes) + '"';
    }

    @Get(value = "/api-docs", produces = MediaType.TEXT_HTML)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<?> apiDocsPage() {
        if (!enabled) {
            return HttpResponse.notFound();
        }
        return HttpResponse.ok(new ModelAndView<>("api-docs", new HashMap<String, Object>()));
    }

    @Get("/openapi.yaml")
    public HttpResponse<byte[]> openApiSpec(HttpRequest<?> request) {
        if (!enabled) {
            return HttpResponse.notFound();
        }
        String ifNoneMatch = request.getHeaders().get(HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch != null && matchesEtag(ifNoneMatch, specEtag)) {
            return HttpResponse.<byte[]>status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, specEtag)
                    .header(HttpHeaders.CACHE_CONTROL, SPEC_CACHE_CONTROL);
        }
        return HttpResponse.ok(specBytes)
                .contentType(APPLICATION_YAML)
                .header(HttpHeaders.ETAG, specEtag)
                .header(HttpHeaders.CACHE_CONTROL, SPEC_CACHE_CONTROL);
    }

    private static boolean matchesEtag(String header, String etag) {
        if ("*".equals(header.trim())) return true;
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            if (trimmed.equals(etag) || trimmed.equals("W/" + etag)) {
                return true;
            }
        }
        return false;
    }

    private static String sha256Prefix(byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
