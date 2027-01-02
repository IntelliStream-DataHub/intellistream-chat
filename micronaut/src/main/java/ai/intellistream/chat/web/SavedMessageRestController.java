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
import ai.intellistream.chat.service.SavedMessageService;
import ai.intellistream.chat.web.dto.SavedMessageDto;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;

import java.time.Duration;
import java.util.List;

@Controller("/api/saved")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class SavedMessageRestController {

    private final SavedMessageService saved;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public SavedMessageRestController(SavedMessageService saved,
                                      CurrentUser currentUser,
                                      RateLimiter rateLimiter) {
        this.saved = saved;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @Get
    public List<SavedMessageDto> list(@QueryValue(defaultValue = "0") int page,
                                      @QueryValue(defaultValue = "50") int size,
                                      Authentication auth,
                                      TenantContext tenant) {
        return saved.listFor(currentUser.resolve(auth, tenant), page, size);
    }

    @Get("/ids")
    public List<Long> idsInChannel(@QueryValue Long channelId, Authentication auth, TenantContext tenant) {
        return saved.savedIdsInChannel(currentUser.resolve(auth, tenant), channelId);
    }

    @Get("/conversation-ids")
    public List<Long> idsInConversation(@QueryValue Long conversationId,
                                        Authentication auth,
                                        TenantContext tenant) {
        return saved.savedIdsInConversation(currentUser.resolve(auth, tenant), conversationId);
    }

    @Put("/messages/{id}")
    public HttpResponse<Void> save(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireBudget(me);
        saved.saveChannelMessage(id, me);
        return HttpResponse.noContent();
    }

    @Delete("/messages/{id}")
    public HttpResponse<Void> unsave(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireBudget(me);
        saved.unsaveChannelMessage(id, me);
        return HttpResponse.noContent();
    }

    @Put("/conversation-messages/{id}")
    public HttpResponse<Void> saveConversationMessage(@PathVariable Long id,
                                                      Authentication auth,
                                                      TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireBudget(me);
        saved.saveConversationMessage(id, me);
        return HttpResponse.noContent();
    }

    @Delete("/conversation-messages/{id}")
    public HttpResponse<Void> unsaveConversationMessage(@PathVariable Long id,
                                                        Authentication auth,
                                                        TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        requireBudget(me);
        saved.unsaveConversationMessage(id, me);
        return HttpResponse.noContent();
    }

    private void requireBudget(User me) {
        if (!rateLimiter.tryAcquire(me, "message-save", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("save rate exceeded");
        }
    }
}
