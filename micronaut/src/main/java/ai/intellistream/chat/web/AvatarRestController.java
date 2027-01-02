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

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AvatarService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.UserEvent;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.http.server.types.files.SystemFile;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class AvatarRestController {

    private final AvatarService avatarService;
    private final UserService userService;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final WsHub wsHub;

    public AvatarRestController(AvatarService avatarService,
                                UserService userService,
                                CurrentUser currentUser,
                                RateLimiter rateLimiter,
                                WsHub wsHub) {
        this.avatarService = avatarService;
        this.userService = userService;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.wsHub = wsHub;
    }

    @Post("/api/profile/avatar")
    @Consumes(MediaType.ALL)
    public HttpResponse<Void> upload(ServerHttpRequest<?> request,
                                     Authentication auth,
                                     TenantContext tenant)
            throws IOException {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "avatar-upload", 5, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("avatar upload rate exceeded");
        }
        ai.intellistream.chat.domain.User saved;
        try (var upload = RawUpload.from(request, false)) {
            saved = avatarService.upload(me, upload.contentType(), upload.body());
        }
        wsHub.broadcastToTenant(me.tenantId(), "/topic/users",
                UserEvent.avatarUpdated(saved.username(), saved.avatarVersion()));
        return HttpResponse.noContent();
    }

    @Delete("/api/profile/avatar")
    public HttpResponse<Void> clear(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var cleared = avatarService.clear(me);
        wsHub.broadcastToTenant(me.tenantId(), "/topic/users", UserEvent.avatarRemoved(cleared.username()));
        return HttpResponse.noContent();
    }

    @Get("/api/users/{username}/avatar")
    public HttpResponse<?> get(@PathVariable String username,
                               @Nullable @QueryValue("v") Long versionParam,
                               HttpRequest<?> request,
                               Authentication auth,
                               TenantContext tenant) throws IOException {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "avatar-download", 600, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("avatar download rate exceeded");
        }
        User user;
        try {
            user = userService.requireByUsername(me.tenantId(), username);
        } catch (IllegalArgumentException | ResourceNotFoundException unknownUser) {
            return HttpResponse.notFound();
        }
        var path = avatarService.resolve(user);
        if (path == null || !Files.isRegularFile(path)) {
            return HttpResponse.notFound();
        }
        var version = user.avatarVersion();
        var etag = "\"" + user.avatarStorageKey() + "\"";
        var cacheControl = (versionParam != null && version > 0 && versionParam.longValue() == version)
                ? "private, max-age=86400, immutable"
                : "private, max-age=300";
        if (UploadParts.etagMatches(request, etag)) {
            return HttpResponse.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl);
        }
        var mediaType = UploadParts.parseMediaType(user.avatarContentType());
        return HttpResponse.ok(new SystemFile(path.toFile(), mediaType))
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_LENGTH, Long.toString(Files.size(path)))
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                .header("X-Content-Type-Options", "nosniff");
    }
}
