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

import ai.intellistream.chat.linkpreview.LinkPreviewService;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.server.types.files.SystemFile;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;

import java.time.Duration;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class LinkPreviewImageController {

    private final LinkPreviewService linkPreviews;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public LinkPreviewImageController(LinkPreviewService linkPreviews,
                                      CurrentUser currentUser,
                                      RateLimiter rateLimiter) {
        this.linkPreviews = linkPreviews;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @Get("/api/link-previews/images/{key}")
    public HttpResponse<?> image(@PathVariable String key, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "link-preview-image", 600, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("link preview image rate exceeded");
        }
        var stored = linkPreviews.image(me.tenantId(), key).orElse(null);
        if (stored == null) {
            return HttpResponse.notFound();
        }
        var media = UploadParts.parseMediaType(stored.contentType());
        return HttpResponse.ok(new SystemFile(stored.path().toFile(), media))
                .contentType(media)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=86400, immutable")
                .header("X-Content-Type-Options", "nosniff");
    }
}
