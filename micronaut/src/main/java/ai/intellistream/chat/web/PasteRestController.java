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

import ai.intellistream.chat.paste.HtmlToMarkdownConverter;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import io.micronaut.http.MediaType;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.json.JsonMapper;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;

@Controller("/api/paste")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class PasteRestController {

    static final int MAX_REQUEST_BYTES = 1_048_576;

    private final HtmlToMarkdownConverter converter;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final JsonMapper jsonMapper;

    public PasteRestController(HtmlToMarkdownConverter converter,
                               CurrentUser currentUser,
                               RateLimiter rateLimiter,
                               JsonMapper jsonMapper) {
        this.converter = converter;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.jsonMapper = jsonMapper;
    }

    @Post("/markdown")
    @Consumes(MediaType.ALL)
    public PasteMarkdownResponse convertRequest(ServerHttpRequest<?> request,
                                                Authentication auth,
                                                TenantContext tenant)
            throws IOException {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "paste-convert", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("paste conversion rate exceeded");
        }
        var byteBody = request.byteBody();
        long declared = byteBody.expectedLength().orElse(request.getContentLength());
        if (declared > MAX_REQUEST_BYTES) {
            byteBody.allowDiscard();
            return PasteMarkdownResponse.plain();
        }
        byte[] raw;
        try (var in = byteBody.toInputStream()) {
            raw = readBounded(in, MAX_REQUEST_BYTES);
        }
        if (raw == null || raw.length == 0) {
            return PasteMarkdownResponse.plain();
        }
        PasteMarkdownRequest body;
        try {
            body = jsonMapper.readValue(raw, PasteMarkdownRequest.class);
        } catch (Exception e) {
            return PasteMarkdownResponse.plain();
        }
        return convertBody(body);
    }

    private PasteMarkdownResponse convertBody(@Nullable PasteMarkdownRequest body) {
        var html = body == null ? null : body.html();
        if (html == null || html.length() > HtmlToMarkdownConverter.MAX_HTML_CHARS) {
            return PasteMarkdownResponse.plain();
        }
        var result = converter.convert(html);
        return result.convertible()
                ? new PasteMarkdownResponse(true, result.markdown())
                : PasteMarkdownResponse.plain();
    }

    private static byte @Nullable [] readBounded(java.io.InputStream in, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        var buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    @Serdeable
    public record PasteMarkdownRequest(@Nullable String html) {}

    @Serdeable
    public record PasteMarkdownResponse(boolean convert, @Nullable String markdown) {
        static PasteMarkdownResponse plain() {
            return new PasteMarkdownResponse(false, null);
        }
    }
}
