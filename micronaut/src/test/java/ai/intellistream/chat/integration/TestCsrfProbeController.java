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

package ai.intellistream.chat.integration;

import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/** Test-only endpoints used by {@link SecurityBoundaryIT} to exercise CSRF, Bearer isolation, and HTML suspension pages. */
@Controller
class TestCsrfProbeController {

    @Post("/api/test-csrf/open")
    @Secured(SecurityRule.IS_ANONYMOUS)
    public ProbeResult open(@Nullable Authentication auth) {
        return new ProbeResult(true, auth == null ? "anon" : auth.getName());
    }

    @Post(value = "/api/test-csrf/form", consumes = MediaType.APPLICATION_FORM_URLENCODED)
    @Secured(SecurityRule.IS_ANONYMOUS)
    public ProbeResult form(@Body Map<String, String> body, @Nullable Authentication auth) {
        return new ProbeResult(true, auth == null ? "anon" : auth.getName());
    }

    @Post("/api/test-csrf/authed")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public ProbeResult authed(Authentication auth) {
        return new ProbeResult(true, auth.getName());
    }

    @Get(value = "/test-page", produces = MediaType.TEXT_HTML)
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public String testPage() {
        return "<html><body>ok</body></html>";
    }

    @Serdeable
    public record ProbeResult(boolean ok, String who) {}
}
