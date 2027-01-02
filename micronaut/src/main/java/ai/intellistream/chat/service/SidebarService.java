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

package ai.intellistream.chat.service;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.web.dto.ChannelBrowseDto;
import ai.intellistream.chat.web.dto.ChannelSidebarDto;
import ai.intellistream.chat.web.dto.SidebarView;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Builds the tenant-scoped left-sidebar channel list, directory browse view, and channel search.
 */
@Singleton
public class SidebarService {

    public static final int SUGGESTION_COUNT = 5;
    public static final int BROWSE_LIMIT = 200;

    private final ChannelRepository channelRepository;
    private final ChannelMemberRepository memberRepository;
    private final ReadStateService readStateService;

    public SidebarService(ChannelRepository channelRepository,
                          ChannelMemberRepository memberRepository,
                          ReadStateService readStateService) {
        this.channelRepository = channelRepository;
        this.memberRepository = memberRepository;
        this.readStateService = readStateService;
    }

    @ReadOnly
    public SidebarView joinedFor(User user) {
        var notifyDefault = accountDefaultOf(user);
        var notifyDmDefault = notifyDmDefault(user);
        var memberships = memberRepository.findLiveMembershipsForUser(user.id());
        if (memberships.isEmpty()) {
            return new SidebarView(List.of(), largestPublic(user.tenantId(), Set.of(), SUGGESTION_COUNT),
                    notifyDefault, notifyDmDefault);
        }

        var ids = memberships.stream().map(m -> m.channelId()).toList();
        var channelById = new HashMap<Long, Channel>(ids.size());
        for (var c : channelRepository.findByTenantIdAndIdIn(user.tenantId(), ids)) {
            channelById.put(c.id(), c);
        }

        var rows = new ArrayList<ChannelSidebarDto>(memberships.size());
        for (var m : memberships) {
            var c = channelById.get(m.channelId());
            if (c != null) {
                rows.add(ChannelSidebarDto.joined(c, m));
            }
        }

        var unread = readStateService.unreadCounts(user, ids);
        var mentions = readStateService.mentionCounts(user, ids);
        rows.replaceAll(d -> d.withCounts(
                unread.getOrDefault(d.id(), 0L), mentions.getOrDefault(d.id(), 0L)));
        rows.sort(ChannelSidebarDto.BY_NAME);
        return new SidebarView(List.copyOf(rows), List.of(), notifyDefault, notifyDmDefault);
    }

    @ReadOnly
    public List<ChannelBrowseDto> browse(User user) {
        var joined = new HashSet<Long>(memberRepository.findChannelIdsForUser(user.id()));
        return largestPublic(user.tenantId(), joined, BROWSE_LIMIT);
    }

    private List<ChannelBrowseDto> largestPublic(long tenantId, Set<Long> joinedIds, int limit) {
        var rows = channelRepository.findLargestPublic(tenantId, limit);
        var out = new ArrayList<ChannelBrowseDto>(rows.size());
        for (var r : rows) {
            out.add(new ChannelBrowseDto(r.id(), r.slug(), r.name(), r.description(),
                    r.memberCount(), joinedIds.contains(r.id())));
        }
        return List.copyOf(out);
    }

    private static NotificationLevel notifyDmDefault(User user) {
        var stored = user.notifyDmDefault();
        return stored == null ? NotificationLevel.ALL : stored;
    }

    private static NotificationLevel accountDefaultOf(User user) {
        var stored = user.notifyDefault();
        return stored == null ? NotificationLevel.ACCOUNT_FALLBACK : stored;
    }

    @ReadOnly
    public List<ChannelSidebarDto> search(User user, @Nullable String query, int limit) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.length() < 2) {
            return List.of();
        }
        int capped = Math.min(Math.max(limit, 1), 50);
        String pattern = UserService.containsPattern(trimmed);
        var matches = channelRepository.searchVisibleTo(user.tenantId(), pattern, user.id(), capped);
        if (matches.isEmpty()) {
            return List.of();
        }
        var membershipByChannelId = new HashMap<Long, ai.intellistream.chat.domain.ChannelMember>();
        for (var m : memberRepository.findByUserId(user.id())) {
            membershipByChannelId.putIfAbsent(m.channelId(), m);
        }
        return matches.stream()
                .map(c -> {
                    var membership = membershipByChannelId.get(c.id());
                    return membership == null
                            ? ChannelSidebarDto.notJoined(c)
                            : ChannelSidebarDto.joined(c, membership);
                })
                .toList();
    }

    @ReadOnly
    public boolean isAdminForAny(User user) {
        return memberRepository.existsByUserIdAndRole(user.id(), ChannelRole.ADMIN);
    }

    @ReadOnly
    public @Nullable Channel resolve(long tenantId, Long id) {
        return channelRepository.findByIdAndTenantId(id, tenantId).orElse(null);
    }

    @ReadOnly
    public @Nullable Channel resolve(Long id) {
        return channelRepository.findById(id).orElse(null);
    }
}
