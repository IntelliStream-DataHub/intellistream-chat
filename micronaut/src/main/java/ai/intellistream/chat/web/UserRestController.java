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
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.MentionCandidateDto;
import ai.intellistream.chat.web.dto.UserProfileDto;
import ai.intellistream.chat.web.dto.UserSearchResultDto;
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
import java.util.List;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class UserRestController {

    private final UserService userService;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final MentionService mentionService;

    public UserRestController(UserService userService,
                              CurrentUser currentUser,
                              RateLimiter rateLimiter,
                              ChannelService channelService,
                              ConversationService conversationService,
                              MentionService mentionService) {
        this.userService = userService;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.mentionService = mentionService;
    }

    @Get("/api/users/directory")
    public List<UserSearchResultDto> directory(
            @QueryValue(defaultValue = "") String username,
            @QueryValue(defaultValue = "") String emailDomain,
            @QueryValue(defaultValue = "true") boolean recent,
            Authentication auth,
            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "user-search", 60, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("search rate exceeded");
        }
        return userService.searchDirectory(me.tenantId(), username, emailDomain, recent,
                        UserService.MAX_INVITE_CANDIDATES)
                .stream()
                .map(UserSearchResultDto::from)
                .toList();
    }

    @Get("/api/users/{username}")
    public UserProfileDto profile(@PathVariable String username, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "user-profile-lookup", 120, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("profile lookup rate exceeded");
        }
        return UserProfileDto.from(userService.requireByUsername(me.tenantId(), username));
    }

    @Get("/api/mention-candidates")
    public List<MentionCandidateDto> mentionCandidates(
            @Nullable @QueryValue Long channelId,
            @Nullable @QueryValue Long conversationId,
            @QueryValue(defaultValue = "") String q,
            @QueryValue(defaultValue = "8") int limit,
            Authentication auth,
            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "mention-candidates", 120, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("mention lookup rate exceeded");
        }
        if ((channelId == null) == (conversationId == null)) {
            throw new PublicBadRequestException("Provide exactly one of channelId or conversationId");
        }
        if (channelId != null) {
            var channel = channelService.requireById(me.tenantId(), channelId);
            channelService.requireWriteAccess(channel, me);
            return mentionService.candidatesInChannel(channel, q, limit);
        }
        var conversation = conversationService.requireById(me.tenantId(), conversationId);
        conversationService.requireMember(conversation, me);
        return mentionService.candidatesInConversation(conversation, q, limit);
    }
}
