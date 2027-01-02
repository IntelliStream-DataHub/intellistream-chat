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
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelReadRepository;
import ai.intellistream.chat.repository.MessageMentionRepository;
import ai.intellistream.chat.repository.MessageRepository;
import io.micronaut.transaction.annotation.ReadOnly;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Tracks per-user read markers per channel and answers unread / mention counts.
 */
@Singleton
public class ReadStateService {

    private final ChannelReadRepository readRepo;
    private final MessageRepository messageRepo;
    private final MessageMentionRepository mentionRepo;

    public ReadStateService(ChannelReadRepository readRepo,
                            MessageRepository messageRepo,
                            MessageMentionRepository mentionRepo) {
        this.readRepo = readRepo;
        this.messageRepo = messageRepo;
        this.mentionRepo = mentionRepo;
    }

    @Transactional
    public void markRead(Channel channel, User user) {
        readRepo.upsertLastRead(channel.id(), user.id(), Instant.now());
    }

    @ReadOnly
    public Map<Long, Long> unreadCounts(User viewer, Collection<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) return Map.of();
        var result = new HashMap<Long, Long>();
        for (var row : messageRepo.countUnreadPerChannel(viewer.id(), channelIds)) {
            result.put(row.id(), row.count());
        }
        return result;
    }

    @ReadOnly
    public Map<Long, Long> mentionCounts(User viewer, Collection<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) return Map.of();
        var result = new HashMap<Long, Long>();
        for (var row : mentionRepo.countMentionsPerChannel(viewer.id(), channelIds)) {
            result.put(row.id(), row.count());
        }
        return result;
    }

    @Transactional
    public int markAllMentionedChannelsRead(User viewer) {
        return readRepo.markAllChannelsWithUnreadMentionsRead(viewer.id(), Instant.now());
    }
}
