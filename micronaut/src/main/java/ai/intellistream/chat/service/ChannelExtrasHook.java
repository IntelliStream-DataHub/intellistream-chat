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
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.PollDto;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Decoupled hook for slash commands, polls, and link previews implemented in Phase 6.
 */
public interface ChannelExtrasHook {

    record SlashNotice(String level, String text) {}

    record SlashResult(boolean handled, @Nullable Message message, @Nullable SlashNotice notice) {
        public static SlashResult notHandled() {
            return new SlashResult(false, null, null);
        }
    }

    record ParsedPollEdit(String question, List<String> options, String hostBody) {}

    default SlashResult dispatchSlash(Channel channel, User user, String body) {
        return SlashResult.notHandled();
    }

    default @Nullable ParsedPollEdit parseEditedPollCommand(String body) {
        return null;
    }

    default void updatePoll(Message message, String question, List<String> options) {}

    default @Nullable PollDto pollFor(long messageId, User viewer) {
        return null;
    }

    default Map<Long, PollDto> pollsForMessages(Collection<Long> messageIds, User viewer) {
        return Map.of();
    }

    default List<MessageDto> decorateChannelMessages(long tenantId, List<MessageDto> messages) {
        return decorateChannelMessages(messages);
    }

    default List<MessageDto> decorateChannelMessages(List<MessageDto> messages) {
        return messages;
    }

    default MessageDto decorateChannelMessage(long tenantId, MessageDto message) {
        return decorateChannelMessage(message);
    }

    default MessageDto decorateChannelMessage(MessageDto message) {
        return message;
    }

    default List<ConversationMessageDto> decorateConversationMessages(long tenantId, List<ConversationMessageDto> messages) {
        return decorateConversationMessages(messages);
    }

    default List<ConversationMessageDto> decorateConversationMessages(List<ConversationMessageDto> messages) {
        return messages;
    }

    default ConversationMessageDto decorateConversationMessage(long tenantId, ConversationMessageDto message) {
        return decorateConversationMessage(message);
    }

    default ConversationMessageDto decorateConversationMessage(ConversationMessageDto message) {
        return message;
    }

    default void unfurlChannelMessage(long tenantId, MessageDto dto) {
        unfurlChannelMessage(dto);
    }

    default void unfurlChannelMessage(MessageDto dto) {}

    default void unfurlConversationMessage(long tenantId, ConversationMessageDto dto) {
        unfurlConversationMessage(dto);
    }

    default void unfurlConversationMessage(ConversationMessageDto dto) {}

    ChannelExtrasHook NOOP = new ChannelExtrasHook() {};
}
