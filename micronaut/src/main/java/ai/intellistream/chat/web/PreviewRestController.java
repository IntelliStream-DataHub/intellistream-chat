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

import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.MarkdownRenderer;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Map;

@Controller("/api/preview")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class PreviewRestController {

    private final MarkdownRenderer markdown;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public PreviewRestController(MarkdownRenderer markdown,
                                 CurrentUser currentUser,
                                 RateLimiter rateLimiter) {
        this.markdown = markdown;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @Post
    public Map<String, String> preview(@Nullable @Body PreviewRequest body,
                                       Authentication auth,
                                       TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "preview", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("preview rate exceeded");
        }
        var text = body == null || body.body() == null ? "" : body.body();
        if (text.length() > 8000) {
            throw new IllegalArgumentException("Body too long (max 8000 chars)");
        }
        return Map.of("html", markdown.render(me.tenantId(), text));
    }

    @Serdeable
    public record PreviewRequest(@Nullable String body) {}
}
