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
import ai.intellistream.chat.service.ChannelFileService;
import ai.intellistream.chat.service.ChannelService;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class ChannelFileRestController {

    private final ChannelFileService channelFiles;
    private final ChannelService channels;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public ChannelFileRestController(ChannelFileService channelFiles,
                                     ChannelService channels,
                                     CurrentUser currentUser,
                                     RateLimiter rateLimiter) {
        this.channelFiles = channelFiles;
        this.channels = channels;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @Get("/api/channels/{channelId}/files")
    public ChannelFileService.ChannelFilePage list(@PathVariable Long channelId,
                                                   @Nullable @QueryValue("q") String query,
                                                   @QueryValue(value = "page", defaultValue = "0") int page,
                                                   Authentication auth,
                                                   TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "channel-file-list", 120, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("channel-file-list rate exceeded");
        }
        return channelFiles.list(channels.requireById(me.tenantId(), channelId), me, query, page);
    }
}
