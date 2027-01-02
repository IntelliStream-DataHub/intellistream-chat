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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.SearchService.ResultPage;
import ai.intellistream.chat.service.SearchService.ScopeKind;
import ai.intellistream.chat.web.dto.SearchHitDto;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.views.ModelAndView;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Controller("/search")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class SearchPageController {

    private final SearchService searchService;
    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final SearchHitAssembler assembler;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final TimeFormats timeFormats;

    public SearchPageController(SearchService searchService,
                                ChannelService channelService,
                                ConversationService conversationService,
                                SearchHitAssembler assembler,
                                CurrentUser currentUser,
                                RateLimiter rateLimiter,
                                TimeFormats timeFormats) {
        this.searchService = searchService;
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.assembler = assembler;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.timeFormats = timeFormats;
    }

    @Get
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> search(@QueryValue("q") @Nullable String q,
                                                    @QueryValue("scope") @Nullable String scope,
                                                    @QueryValue("channelId") @Nullable Long channelId,
                                                    @QueryValue("conversationId") @Nullable Long conversationId,
                                                    @QueryValue(value = "page", defaultValue = "0") int page,
                                                    Authentication auth,
                                                    TenantContext tenant,
                                                    HttpRequest<?> request) {
        var me = currentUser.resolve(auth, tenant);
        var model = new HashMap<String, Object>();
        timeFormats.into(model, me, request);
        if (!rateLimiter.tryAcquire(me, "search-page", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("search rate exceeded");
        }

        Channel channel = channelId == null ? null : readableChannelOrNull(channelId, me);
        Conversation conversation = conversationId == null ? null : readableConversationOrNull(conversationId, me);
        var kind = SearchScopes.resolve(scope, channel, conversation);
        boolean isAdmin = CurrentUser.isWorkspaceAdmin(auth, tenant);

        String rawQuery = q == null ? "" : q;
        model.put("me", me);
        model.put("query", rawQuery);
        model.put("searchQuery", rawQuery);
        model.put("activeChannel", kind == ScopeKind.CHANNEL ? channel : null);
        model.put("activeChannelId", kind == ScopeKind.CHANNEL && channel != null ? channel.id() : null);
        model.put("activeConversationId", kind == ScopeKind.CONVERSATION && conversation != null ? conversation.id() : null);
        model.put("scope", SearchScopes.wireName(kind));
        model.put("originChannel", channel);
        model.put("originConversation", conversation);
        model.put("canSearchEverywhere", isAdmin);

        String trimmed = rawQuery.trim();
        if (trimmed.isEmpty()) {
            return render(model, ResultPage.empty(0, SearchService.DEFAULT_PAGE_SIZE), List.of(), null);
        }
        try {
            var results = searchService.searchPage(me, isAdmin, trimmed, kind, channel, conversation,
                    page, SearchService.DEFAULT_PAGE_SIZE);
            return render(model, results, assembler.assemble(me, results.hits(), trimmed), null);
        } catch (PublicBadRequestException e) {
            return render(model, ResultPage.empty(0, SearchService.DEFAULT_PAGE_SIZE), List.of(), e.getMessage());
        } catch (AccessDeniedException e) {
            return render(model, ResultPage.empty(0, SearchService.DEFAULT_PAGE_SIZE), List.of(),
                    "That scope is only available to workspace admins.");
        }
    }

    private static ModelAndView<Map<String, Object>> render(Map<String, Object> model,
                                                            ResultPage results,
                                                            List<SearchHitDto> hits,
                                                            @Nullable String error) {
        model.put("results", results);
        model.put("hits", hits);
        model.put("error", error);
        return new ModelAndView<>("search", model);
    }

    private @Nullable Channel readableChannelOrNull(Long id, User me) {
        try {
            var channel = channelService.requireById(me.tenantId(), id);
            channelService.requireMember(channel, me);
            return channel;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private @Nullable Conversation readableConversationOrNull(Long id, User me) {
        try {
            var conversation = conversationService.requireById(me.tenantId(), id);
            conversationService.requireMember(conversation, me);
            return conversation;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
