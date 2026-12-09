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

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.context.request.WebRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Serves the interactive Redoc API reference ({@code GET /api-docs}) and the canonical OpenAPI 3.1
 * specification ({@code GET /openapi.yaml}).
 *
 * <p>Both routes are public by default (read-only API documentation, no user data) and can be
 * switched off in deployments that prefer not to advertise their API surface via
 * {@code ichat.api-docs.enabled=false}.
 */
@Controller
public class ApiDocsController {

    private static final MediaType APPLICATION_YAML =
            new MediaType("application", "yaml", StandardCharsets.UTF_8);
    private static final CacheControl SPEC_CACHE_CONTROL =
            CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic();

    private final boolean enabled;
    private final byte[] specBytes;
    private final String specEtag;

    public ApiDocsController(@Value("${ichat.api-docs.enabled:true}") boolean enabled) throws IOException {
        this.enabled = enabled;
        var resource = new ClassPathResource("openapi/openapi.yaml");
        this.specBytes = resource.getContentAsByteArray();
        this.specEtag = '"' + sha256Prefix(this.specBytes) + '"';
    }

    @GetMapping("/api-docs")
    public String apiDocsPage(HttpServletResponse response) {
        if (!enabled) {
            // Set status directly instead of throwing ResponseStatusException: sendError(404)
            // triggers an internal /error dispatch that webFilterChain would redirect to Keycloak
            // for unauthenticated callers.
            response.setStatus(HttpStatus.NOT_FOUND.value());
            return null;
        }
        return "api-docs";
    }

    @GetMapping("/openapi.yaml")
    public ResponseEntity<byte[]> openApiSpec(WebRequest request) {
        if (!enabled) {
            return ResponseEntity.notFound().build();
        }
        if (request != null && request.checkNotModified(specEtag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(specEtag)
                    .cacheControl(SPEC_CACHE_CONTROL)
                    .build();
        }
        return ResponseEntity.ok()
                .contentType(APPLICATION_YAML)
                .eTag(specEtag)
                .cacheControl(SPEC_CACHE_CONTROL)
                .body(specBytes);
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
