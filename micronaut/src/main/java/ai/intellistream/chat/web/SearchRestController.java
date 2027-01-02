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
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.web.dto.SearchHitDto;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;

@Controller("/api/search")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class SearchRestController {

    private final SearchService searchService;
    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final CurrentUser currentUser;
    private final SearchHitAssembler assembler;
    private final RateLimiter rateLimiter;

    public SearchRestController(SearchService searchService,
                                ChannelService channelService,
                                ConversationService conversationService,
                                CurrentUser currentUser,
                                SearchHitAssembler assembler,
                                RateLimiter rateLimiter) {
        this.searchService = searchService;
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.currentUser = currentUser;
        this.assembler = assembler;
        this.rateLimiter = rateLimiter;
    }

    @Get
    public List<SearchHitDto> search(@QueryValue(value = "q", defaultValue = "") String q,
                                     @Nullable @QueryValue("channelId") Long channelId,
                                     @Nullable @QueryValue("conversationId") Long conversationId,
                                     @Nullable @QueryValue("scope") String scope,
                                     @QueryValue(defaultValue = "50") int limit,
                                     Authentication auth,
                                     TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "search", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("search rate exceeded");
        }
        var channel = channelId == null ? null : channelService.requireById(me.tenantId(), channelId);
        var conversation = conversationId == null ? null : conversationService.requireById(me.tenantId(), conversationId);
        var kind = SearchScopes.resolve(scope, channel, conversation);
        var page = searchService.searchPage(me, CurrentUser.isWorkspaceAdmin(auth, tenant), q, kind, channel, conversation, 0, limit);
        return assembler.assemble(me, page.hits(), q);
    }
}
