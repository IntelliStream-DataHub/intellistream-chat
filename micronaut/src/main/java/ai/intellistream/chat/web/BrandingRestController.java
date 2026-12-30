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
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.http.server.types.files.SystemFile;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

@Controller
@Secured(SecurityRule.IS_ANONYMOUS)
@ExecuteOn(TaskExecutors.BLOCKING)
public class BrandingRestController {

    private final AppSettingsService settings;
    private final Path brandingDir;

    public BrandingRestController(AppSettingsService settings,
                                  @Value("${ichat.branding.dir:./data/branding}") String brandingDirPath) {
        this.settings = settings;
        this.brandingDir = Path.of(brandingDirPath).toAbsolutePath().normalize();
    }

    @Get("/branding/logo")
    public HttpResponse<?> logo(@Nullable @QueryValue("v") Long versionParam,
                                HttpRequest<?> request) throws IOException {
        var s = settings.current();
        if (!s.hasCustomLogo()) {
            return HttpResponse.temporaryRedirect(URI.create("/img/logo.svg"))
                    .status(HttpStatus.FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache");
        }
        var path = brandingDir.resolve(s.logoPath()).normalize();
        if (!path.startsWith(brandingDir) || !Files.isRegularFile(path)) {
            return HttpResponse.notFound();
        }
        var version = s.logoVersion();
        var etag = "\"" + s.logoPath() + "-" + version + "\"";
        var cacheControl = (versionParam != null && version > 0 && versionParam.longValue() == version)
                ? "public, max-age=31536000, immutable"
                : "public, max-age=86400";
        if (UploadParts.etagMatches(request, etag)) {
            return HttpResponse.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl);
        }
        var declared = s.logoContentType() == null ? "" : s.logoContentType().toLowerCase(Locale.ROOT);
        int semi = declared.indexOf(';');
        var bareDeclared = (semi >= 0 ? declared.substring(0, semi) : declared).strip();
        var isSvg = bareDeclared.equals("image/svg+xml");
        var media = UploadParts.parseMediaType(declared);
        var resp = HttpResponse.ok(new SystemFile(path.toFile(), media))
                .contentType(media)
                .header(HttpHeaders.CONTENT_LENGTH, Long.toString(Files.size(path)))
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                .header("X-Content-Type-Options", "nosniff");
        if (isSvg) {
            resp.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"logo.svg\"");
        }
        return resp;
    }
}
