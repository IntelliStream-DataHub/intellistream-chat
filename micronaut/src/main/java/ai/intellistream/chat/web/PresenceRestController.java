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

import ai.intellistream.chat.domain.PresenceKind;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.PresenceService;
import ai.intellistream.chat.web.dto.PresenceDto;
import ai.intellistream.chat.web.dto.SetPresenceKindRequest;
import ai.intellistream.chat.web.dto.SetStatusRequest;
import ai.intellistream.chat.ws.PresenceBroadcaster;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

@Controller("/api/presence")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class PresenceRestController {

    private static final int MAX_LOOKUP = 200;

    private final PresenceService presenceService;
    private final CurrentUser currentUser;
    private final PresenceBroadcaster broadcaster;
    private final RateLimiter rateLimiter;

    public PresenceRestController(PresenceService presenceService,
                                  CurrentUser currentUser,
                                  PresenceBroadcaster broadcaster,
                                  RateLimiter rateLimiter) {
        this.presenceService = presenceService;
        this.currentUser = currentUser;
        this.broadcaster = broadcaster;
        this.rateLimiter = rateLimiter;
    }

    @Get
    public List<PresenceDto> get(@Nullable @QueryValue("usernames") String usernames,
                                 Authentication auth,
                                 TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (usernames == null || usernames.isBlank()) return List.of();
        var split = Arrays.stream(usernames.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .limit(MAX_LOOKUP)
                .toList();
        return presenceService.presenceFor(me, split);
    }

    @Post("/status")
    public PresenceDto setStatus(@Body SetStatusRequest body, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me);
        var dto = presenceService.setStatus(me, body.emoji(), body.text(), body.clearAt());
        broadcaster.publish(me.tenantId(), dto);
        return dto;
    }

    @Delete("/status")
    public PresenceDto clearStatus(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me);
        var dto = presenceService.clearStatus(me);
        broadcaster.publish(me.tenantId(), dto);
        return dto;
    }

    @Put("/kind")
    public PresenceDto setKind(@Nullable @Body SetPresenceKindRequest body,
                               Authentication auth,
                               TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me);
        var kind = body == null || body.kind() == null ? PresenceKind.ACTIVE : body.kind();
        var dto = presenceService.setKind(me, kind);
        broadcaster.publish(me.tenantId(), dto);
        return dto;
    }

    @Delete("/kind")
    public PresenceDto clearKind(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me);
        var dto = presenceService.clearKind(me);
        broadcaster.publish(me.tenantId(), dto);
        return dto;
    }

    private void requireRate(User me) {
        if (!rateLimiter.tryAcquire(me, "presence-mutate", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("presence update rate exceeded");
        }
    }
}
