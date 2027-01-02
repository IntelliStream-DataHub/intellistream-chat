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
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.MessageSave;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.ConversationRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.MessageSaveRepository;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.SavedMessageDto;
import io.micronaut.transaction.annotation.ReadOnly;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Saved messages — the private, per-user, cross-room reading queue. Re-checks readability on read
 * and withholds content from private channels or conversations the user is no longer a member of.
 */
@Singleton
public class SavedMessageService {

    public static final int MAX_PAGE_SIZE = 100;

    private final MessageSaveRepository saves;
    private final MessageRepository messages;
    private final ChannelRepository channels;
    private final ConversationRepository conversations;
    private final ConversationMessageRepository conversationMessages;
    private final ConversationMemberRepository conversationMembers;
    private final UserService userService;
    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final MarkdownRenderer markdown;

    public SavedMessageService(MessageSaveRepository saves,
                               MessageRepository messages,
                               ChannelRepository channels,
                               ConversationRepository conversations,
                               ConversationMessageRepository conversationMessages,
                               ConversationMemberRepository conversationMembers,
                               UserService userService,
                               ChannelService channelService,
                               ConversationService conversationService,
                               MarkdownRenderer markdown) {
        this.saves = saves;
        this.messages = messages;
        this.channels = channels;
        this.conversations = conversations;
        this.conversationMessages = conversationMessages;
        this.conversationMembers = conversationMembers;
        this.userService = userService;
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.markdown = markdown;
    }

    @Transactional
    public void saveChannelMessage(Long messageId, User actor) {
        var message = messages.findLiveById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
        var channel = channelService.requireById(message.channelId());
        channelService.requireMember(channel, actor);
        saves.insertMessageSaveIgnore(actor.id(), message.id(), Instant.now());
    }

    @Transactional
    public void unsaveChannelMessage(Long messageId, User actor) {
        saves.deleteByUserIdAndMessageId(actor.id(), messageId);
    }

    @Transactional
    public void saveConversationMessage(Long messageId, User actor) {
        var message = conversationMessages.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
        var conversation = conversationService.requireById(message.conversationId());
        conversationService.requireMember(conversation, actor);
        saves.insertConversationSaveIgnore(actor.id(), message.id(), Instant.now());
    }

    @Transactional
    public void unsaveConversationMessage(Long messageId, User actor) {
        saves.deleteByUserIdAndConversationMessageId(actor.id(), messageId);
    }

    @ReadOnly
    public boolean hasSavedChannelMessage(User user, Long messageId) {
        return saves.existsByUserIdAndMessageId(user.id(), messageId);
    }

    @ReadOnly
    public boolean hasSavedConversationMessage(User user, Long messageId) {
        return saves.existsByUserIdAndConversationMessageId(user.id(), messageId);
    }

    @ReadOnly
    public long countFor(User user) {
        return saves.countByUserId(user.id());
    }

    @ReadOnly
    public List<Long> savedIdsInChannel(User user, Long channelId) {
        return saves.findSavedMessageIdsInChannel(user.id(), channelId);
    }

    @ReadOnly
    public List<Long> savedIdsInConversation(User user, Long conversationId) {
        return saves.findSavedMessageIdsInConversation(user.id(), conversationId);
    }

    @ReadOnly
    public Set<Long> savedIdsAmong(User user, Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return Set.of();
        return new HashSet<>(saves.findSavedMessageIdsAmong(user.id(), messageIds));
    }

    @ReadOnly
    public List<SavedMessageDto> listFor(User viewer, int page, int size) {
        int capped = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        // Compute in long so a large page parameter cannot overflow int into a negative SQL OFFSET.
        long offsetLong = (long) Math.max(page, 0) * capped;
        if (offsetLong > Integer.MAX_VALUE) {
            return List.of();
        }
        int offset = (int) offsetLong;
        var rows = saves.findPageForUser(viewer.id(), capped, offset);
        if (rows.isEmpty()) {
            return List.of();
        }

        var joinedChannelIds = new HashSet<Long>(channelService.listChannelIdsForUser(viewer));
        var memberConversationIds = new HashSet<Long>(conversationService.listConversationIdsForUser(viewer));

        var msgIds = new ArrayList<Long>();
        var convMsgIds = new ArrayList<Long>();
        for (var s : rows) {
            if (s.messageId() != null) msgIds.add(s.messageId());
            if (s.conversationMessageId() != null) convMsgIds.add(s.conversationMessageId());
        }

        Map<Long, Message> msgMap = new HashMap<>();
        Set<Long> channelIdsToLoad = new HashSet<>();
        Set<Long> authorIdsToLoad = new HashSet<>();
        if (!msgIds.isEmpty()) {
            for (var m : messages.findLiveByIdIn(msgIds)) {
                msgMap.put(m.id(), m);
                channelIdsToLoad.add(m.channelId());
                authorIdsToLoad.add(m.authorId());
            }
        }

        Map<Long, ConversationMessage> convMsgMap = new HashMap<>();
        Set<Long> convIdsToLoad = new HashSet<>();
        if (!convMsgIds.isEmpty()) {
            for (var cm : conversationMessages.findByIdIn(convMsgIds)) {
                convMsgMap.put(cm.id(), cm);
                convIdsToLoad.add(cm.conversationId());
                authorIdsToLoad.add(cm.authorId());
            }
        }

        Map<Long, Channel> channelMap = new HashMap<>();
        if (!channelIdsToLoad.isEmpty()) {
            for (var ch : channels.findByTenantIdAndIdIn(viewer.tenantId(), channelIdsToLoad)) {
                channelMap.put(ch.id(), ch);
            }
        }

        Map<Long, Conversation> convMap = new HashMap<>();
        if (!convIdsToLoad.isEmpty()) {
            for (var c : conversations.findByTenantIdAndIdIn(viewer.tenantId(), convIdsToLoad)) {
                convMap.put(c.id(), c);
            }
        }

        Map<Long, User> authorMap = userService.findByIdMapInTenant(viewer.tenantId(), authorIdsToLoad);
        var directLabels = directConversationLabels(viewer, convMap, memberConversationIds);

        var readableBodies = new ArrayList<String>(rows.size());
        for (var save : rows) {
            if (save.messageId() != null) {
                var msg = msgMap.get(save.messageId());
                if (msg == null) continue;
                var ch = channelMap.get(msg.channelId());
                if (ch != null && (ch.type() == ChannelType.PUBLIC || joinedChannelIds.contains(ch.id()))) {
                    readableBodies.add(msg.bodyMarkdown());
                }
            } else if (save.conversationMessageId() != null) {
                var cm = convMsgMap.get(save.conversationMessageId());
                if (cm != null && memberConversationIds.contains(cm.conversationId())) {
                    readableBodies.add(cm.bodyMarkdown());
                }
            }
        }
        var knownMentions = markdown.resolveMentionUsernames(viewer.tenantId(), readableBodies);

        var out = new ArrayList<SavedMessageDto>(rows.size());
        for (var save : rows) {
            if (save.messageId() != null) {
                var msg = msgMap.get(save.messageId());
                if (msg == null) continue;
                var ch = channelMap.get(msg.channelId());
                if (ch == null) continue;
                out.add(channelRow(save, msg, ch, authorMap.get(msg.authorId()), joinedChannelIds, knownMentions));
            } else if (save.conversationMessageId() != null) {
                var cm = convMsgMap.get(save.conversationMessageId());
                if (cm == null) continue;
                var conv = convMap.get(cm.conversationId());
                if (conv == null) continue;
                out.add(conversationRow(save, cm, conv, authorMap.get(cm.authorId()),
                        memberConversationIds, directLabels, knownMentions));
            }
        }
        return out;
    }

    private SavedMessageDto channelRow(MessageSave save, Message message, Channel channel,
                                       User author, Set<Long> joinedChannelIds, Set<String> knownMentions) {
        boolean readable = channel.type() == ChannelType.PUBLIC || joinedChannelIds.contains(channel.id());
        if (!readable) {
            return SavedMessageDto.unreadableChannelSave(save.id(), save.createdAt(),
                    message.id(), channel.id(), channel.name());
        }
        return new SavedMessageDto(
                save.id(),
                save.createdAt(),
                "channel",
                message.id(),
                channel.id(),
                channel.name(),
                channel.isArchived(),
                channel.type() == ChannelType.PRIVATE,
                null,
                null,
                "/channels/" + channel.id() + "?m=" + message.id() + "#m=" + message.id(),
                author == null ? null : author.username(),
                author == null ? null : author.displayName(),
                message.createdAt(),
                message.editedAt(),
                markdown.render(message.bodyMarkdown(), knownMentions),
                true);
    }

    private SavedMessageDto conversationRow(MessageSave save, ConversationMessage message,
                                            Conversation conversation, User author,
                                            Set<Long> memberConversationIds,
                                            Map<Long, String> directLabels,
                                            Set<String> knownMentions) {
        if (!memberConversationIds.contains(conversation.id())) {
            return SavedMessageDto.unreadableConversationSave(save.id(), save.createdAt(),
                    message.id(), conversation.id());
        }
        String label = conversation.type() == ConversationType.GROUP
                ? conversation.title()
                : directLabels.get(conversation.id());
        return new SavedMessageDto(
                save.id(),
                save.createdAt(),
                "conversation",
                message.id(),
                null,
                null,
                false,
                false,
                conversation.id(),
                label,
                "/conversations/" + conversation.id() + "#m=" + message.id(),
                author == null ? null : author.username(),
                author == null ? null : author.displayName(),
                message.createdAt(),
                message.editedAt(),
                markdown.renderInConversation(message.bodyMarkdown(), knownMentions),
                true);
    }

    private Map<Long, String> directConversationLabels(User viewer,
                                                       Map<Long, Conversation> convMap,
                                                       Set<Long> memberConversationIds) {
        var directIds = new ArrayList<Long>();
        for (var c : convMap.values()) {
            if (c.type() == ConversationType.DIRECT && memberConversationIds.contains(c.id())) {
                directIds.add(c.id());
            }
        }
        if (directIds.isEmpty()) return Map.of();
        var labels = new HashMap<Long, String>();
        for (var row : conversationMembers.findCounterparts(directIds, viewer.id())) {
            String displayName = row.displayName();
            labels.putIfAbsent(row.conversationId(),
                    displayName == null || displayName.isBlank() ? row.username() : displayName);
        }
        for (var id : directIds) {
            labels.putIfAbsent(id, ConversationDto.SELF_TITLE);
        }
        return labels;
    }
}
