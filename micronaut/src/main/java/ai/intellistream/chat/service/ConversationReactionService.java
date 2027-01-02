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

import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.ConversationReactionRepository;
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
 * Per-message emoji reactions for direct/group conversations.
 */
@Singleton
public class ConversationReactionService {

    private final ConversationMessageRepository messageRepository;
    private final ConversationReactionRepository reactionRepository;
    private final ConversationService conversationService;

    public ConversationReactionService(ConversationMessageRepository messageRepository,
                                       ConversationReactionRepository reactionRepository,
                                       ConversationService conversationService) {
        this.messageRepository = messageRepository;
        this.reactionRepository = reactionRepository;
        this.conversationService = conversationService;
    }

    @Transactional
    public ConversationMessage addReaction(Long messageId, User actor, String emoji) {
        var message = requireMessage(actor.tenantId(), messageId);
        var conversation = conversationService.requireById(actor.tenantId(), message.conversationId());
        conversationService.requireMember(conversation, actor);
        var trimmed = ReactionService.sanitize(emoji);
        reactionRepository.insertReactionIgnore(message.id(), actor.id(), trimmed, Instant.now());
        return message;
    }

    @Transactional
    public ConversationMessage removeReaction(Long messageId, User actor, String emoji) {
        var message = requireMessage(actor.tenantId(), messageId);
        var conversation = conversationService.requireById(actor.tenantId(), message.conversationId());
        conversationService.requireMember(conversation, actor);
        var trimmed = ReactionService.sanitize(emoji);
        reactionRepository.deleteByConversationMessageIdAndUserIdAndEmoji(message.id(), actor.id(), trimmed);
        return message;
    }

    @ReadOnly
    public List<ReactionGroupDto> groupingsFor(Long messageId, @Nullable User viewer) {
        return ReactionService.collapse(reactionRepository.findWithUserByMessageId(messageId), viewer);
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
            out.put(entry.getKey(), ReactionService.collapse(entry.getValue(), viewer));
        }
        return out;
    }

    private ConversationMessage requireMessage(long tenantId, Long messageId) {
        return messageRepository.findByIdAndTenantId(messageId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
    }
}
