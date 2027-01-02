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

import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.MessageReactionRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.ReactionUserRow;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.web.dto.ReactionGroupDto;
import io.micronaut.transaction.annotation.ReadOnly;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-message emoji reactions for channels.
 */
@Singleton
public class ReactionService {

    private static final int MAX_EMOJI_LEN = 64;

    private final MessageRepository messageRepository;
    private final MessageReactionRepository reactionRepository;
    private final ChannelService channelService;

    public ReactionService(MessageRepository messageRepository,
                           MessageReactionRepository reactionRepository,
                           ChannelService channelService) {
        this.messageRepository = messageRepository;
        this.reactionRepository = reactionRepository;
        this.channelService = channelService;
    }

    @Transactional
    public Message addReaction(Long messageId, User actor, String emoji) {
        var message = requireLiveMessage(actor.tenantId(), messageId);
        var channel = channelService.requireById(actor.tenantId(), message.channelId());
        channelService.requireWriteAccess(channel, actor);
        var trimmed = sanitize(emoji);
        reactionRepository.insertReactionIgnore(message.id(), actor.id(), trimmed, Instant.now());
        return message;
    }

    @Transactional
    public Message removeReaction(Long messageId, User actor, String emoji) {
        var message = requireLiveMessage(actor.tenantId(), messageId);
        var channel = channelService.requireById(actor.tenantId(), message.channelId());
        channelService.requireWriteAccess(channel, actor);
        var trimmed = sanitize(emoji);
        reactionRepository.deleteByMessageIdAndUserIdAndEmoji(message.id(), actor.id(), trimmed);
        return message;
    }

    @ReadOnly
    public List<ReactionGroupDto> groupingsFor(Long messageId, @Nullable User viewer) {
        return collapse(reactionRepository.findWithUserByMessageId(messageId), viewer);
    }

    @ReadOnly
    public Map<Long, List<ReactionGroupDto>> groupingsFor(Collection<Long> messageIds, @Nullable User viewer) {
        if (messageIds == null || messageIds.isEmpty()) return Map.of();
        var rows = reactionRepository.findWithUserByMessageIdIn(messageIds);
        var byMsg = new LinkedHashMap<Long, List<ReactionUserRow>>();
        for (var r : rows) {
            byMsg.computeIfAbsent(r.messageId(), k -> new ArrayList<>()).add(r);
        }
        var out = new HashMap<Long, List<ReactionGroupDto>>(byMsg.size());
        for (var entry : byMsg.entrySet()) {
            out.put(entry.getKey(), collapse(entry.getValue(), viewer));
        }
        return out;
    }

    static List<ReactionGroupDto> collapse(List<ReactionUserRow> rows, @Nullable User viewer) {
        var grouped = new LinkedHashMap<String, List<ReactionUserRow>>();
        for (var r : rows) {
            grouped.computeIfAbsent(r.emoji(), k -> new ArrayList<>()).add(r);
        }
        var out = new ArrayList<ReactionGroupDto>(grouped.size());
        for (var e : grouped.entrySet()) {
            var emoji = e.getKey();
            var entries = e.getValue();
            var usernames = new ArrayList<String>(entries.size());
            boolean mine = false;
            for (var r : entries) {
                usernames.add(r.username());
                if (viewer != null && viewer.id() != null && viewer.id().equals(r.userId())) {
                    mine = true;
                }
            }
            out.add(new ReactionGroupDto(emoji, entries.size(), mine, List.copyOf(usernames)));
        }
        return out;
    }

    private Message requireLiveMessage(long tenantId, Long messageId) {
        return messageRepository.findLiveByIdAndTenantId(messageId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
    }

    static String sanitize(String emoji) {
        if (emoji == null) throw new IllegalArgumentException("Emoji required");
        var trimmed = emoji.trim();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Emoji required");
        if (trimmed.length() > MAX_EMOJI_LEN) {
            throw new IllegalArgumentException("Emoji too long (max " + MAX_EMOJI_LEN + " chars)");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Emoji contains control characters");
            }
        }
        return trimmed;
    }
}
