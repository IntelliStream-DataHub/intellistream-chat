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
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.ReadStateService;
import ai.intellistream.chat.web.dto.MentionInboxItemDto;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

@Controller("/api/mentions")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class MentionRestController {

    private static final int DEFAULT_LIMIT = 20;

    private final MentionService mentionService;
    private final ReadStateService readStateService;
    private final CurrentUser currentUser;

    public MentionRestController(MentionService mentionService,
                                 ReadStateService readStateService,
                                 CurrentUser currentUser) {
        this.mentionService = mentionService;
        this.readStateService = readStateService;
        this.currentUser = currentUser;
    }

    @Get
    public List<MentionInboxItemDto> inbox(@Nullable @QueryValue("limit") Integer limit,
                                           Authentication auth,
                                           TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return mentionService.unreadInbox(me, limit == null ? DEFAULT_LIMIT : limit);
    }

    /** Primitive {@code long} so it serializes as a JSON number rather than an ID string. */
    @Serdeable
    public record UnreadCount(long unread) {}

    @Get("/count")
    public UnreadCount count(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return new UnreadCount(mentionService.unreadInboxCount(me));
    }

    @Post("/read-all")
    public Map<String, Integer> markAllRead(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        int marked = readStateService.markAllMentionedChannelsRead(me);
        return Map.of("channelsMarkedRead", marked);
    }
}
