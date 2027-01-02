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
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.UserFileService;
import ai.intellistream.chat.web.dto.ConversationEvent;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

@Controller("/api/files")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class UserFileRestController {

    private final UserFileService files;
    private final CurrentUser currentUser;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;

    public UserFileRestController(UserFileService files,
                                  CurrentUser currentUser,
                                  WsHub wsHub,
                                  RateLimiter rateLimiter) {
        this.files = files;
        this.currentUser = currentUser;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
    }

    @Get
    public UserFileService.FilePage list(@Nullable @QueryValue("q") String query,
                                         @QueryValue(value = "page", defaultValue = "0") int page,
                                         Authentication auth,
                                         TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "file-manager-list", 120);
        return files.list(me, query, page);
    }

    @Delete("/{scope}/{id}")
    public DeleteFileResponse delete(@PathVariable String scope,
                                     @PathVariable Long id,
                                     Authentication auth,
                                     TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireRate(me, "file-manager-delete", 30);
        var deleted = files.delete(me, UserFileService.Scope.parse(scope), id);

        if (deleted.scope() == UserFileService.Scope.CHANNEL) {
            wsHub.broadcast("/topic/channels/" + deleted.channelId(),
                    MessageEvent.deleted(deleted.messageId(), deleted.channelId(), deleted.parentMessageId()));
        } else {
            wsHub.broadcast("/topic/conversations/" + deleted.conversationId(),
                    ConversationEvent.messageDeleted(deleted.conversationId(), deleted.messageId(),
                            deleted.parentMessageId()));
        }
        return new DeleteFileResponse(deleted.filename(), deleted.bytesFreed());
    }

    private void requireRate(User me, String action, int perMinute) {
        if (!rateLimiter.tryAcquire(me, action, perMinute, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException(action + " rate exceeded");
        }
    }

    @Serdeable
    public record DeleteFileResponse(String filename, Long bytesFreed) {}
}
