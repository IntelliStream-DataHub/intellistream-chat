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

import ai.intellistream.chat.calls.CallProperties;
import ai.intellistream.chat.calls.TurnCredentialService;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.web.dto.IceConfigDto;
import ai.intellistream.chat.web.dto.IceServerDto;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Controller("/api/calls")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class CallRestController {

    private final CallProperties properties;
    private final TurnCredentialService turnCredentials;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public CallRestController(CallProperties properties,
                              TurnCredentialService turnCredentials,
                              CurrentUser currentUser,
                              RateLimiter rateLimiter) {
        this.properties = properties;
        this.turnCredentials = turnCredentials;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @Get("/ice")
    public IceConfigDto ice(Authentication auth, TenantContext tenant) {
        var user = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(user, "call-ice", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("ICE configuration rate exceeded");
        }
        if (!properties.isConfigured()) {
            return IceConfigDto.unavailable();
        }
        var servers = new ArrayList<IceServerDto>(2);
        if (!properties.isForceRelay() && !properties.getStunUrls().isEmpty()) {
            servers.add(IceServerDto.stun(properties.getStunUrls()));
        }
        var credential = turnCredentials.mint(user.username());
        servers.add(new IceServerDto(
                properties.getTurnUrls(), credential.username(), credential.credential()));
        return new IceConfigDto(
                true,
                properties.isVideo(),
                properties.isForceRelay() ? "relay" : "all",
                List.copyOf(servers));
    }
}
