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

package ai.intellistream.chat.ws;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.UnauthenticatedException;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * Load-benchmark helper ({@code @Requires(env = "bench")} — never registered in production) that
 * ensures {@code count} public benchmark channels exist in PostgreSQL 18 and returns their ids.
 */
@Controller("/api/bench")
@Requires(env = "bench")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class BenchSetupController {

    private final CurrentUser currentUser;
    private final ChannelRepository channels;
    private final ChannelMemberRepository members;

    public BenchSetupController(CurrentUser currentUser,
                                ChannelRepository channels,
                                ChannelMemberRepository members) {
        this.currentUser = currentUser;
        this.channels = channels;
        this.members = members;
    }

    @Post("/setup-rooms")
    @Transactional
    public SetupResponse setupRooms(@QueryValue(defaultValue = "2000") int count,
                                    Authentication auth,
                                    HttpRequest<?> request) {
        TenantContext tenant = request.getAttribute(TenantContext.REQUEST_ATTR, TenantContext.class)
                .orElseThrow(() -> new UnauthenticatedException("Tenant context required"));
        var user = currentUser.resolve(auth, tenant);
        long tenantId = user.tenantId();
        int clamped = Math.max(1, Math.min(count, 10_000));
        List<Long> ids = new ArrayList<>(clamped);
        for (int i = 1; i <= clamped; i++) {
            final int roomNum = i;
            String slug = "bench-room-" + roomNum;
            var existing = channels.findByTenantIdAndSlug(tenantId, slug);
            Channel ch = existing.orElseGet(() -> {
                var saved = channels.save(Channel.createNew(
                        tenantId, slug, "Bench Room " + roomNum, null, ChannelType.PUBLIC, user.id()));
                members.save(ChannelMember.createNew(tenantId, saved.id(), user.id(), ChannelRole.ADMIN));
                return saved;
            });
            ids.add(ch.id());
        }
        return new SetupResponse(ids);
    }

    @Serdeable
    public record SetupResponse(List<Long> roomIds) {}
}
