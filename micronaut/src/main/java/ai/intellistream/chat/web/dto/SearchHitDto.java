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

package ai.intellistream.chat.web.dto;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

@Serdeable
public record SearchHitDto(
        Long id,
        String scope,
        @Nullable Long channelId,
        @Nullable String channelName,
        boolean channelJoined,
        @Nullable Long conversationId,
        @Nullable String conversationType,
        @Nullable String conversationTitle,
        String url,
        String authorUsername,
        @Nullable String authorDisplayName,
        boolean authorHasAvatar,
        long authorAvatarVersion,
        String bodyMarkdown,
        String bodyHtml,
        @Nullable String bodySnippet,
        List<String> matchedFilenames,
        Instant createdAt,
        @Nullable Instant editedAt
) {

    public static SearchHitDto ofChannel(Message message, Channel channel, User author,
                                         boolean joined, String html, @Nullable String snippet,
                                         List<String> matchedFilenames) {
        return new SearchHitDto(
                message.id(),
                "channel",
                channel.id(),
                channel.name(),
                joined,
                null, null, null,
                "/channels/" + channel.id() + "?m=" + message.id() + "#m=" + message.id(),
                author.username(),
                author.displayName(),
                author.hasAvatar(),
                author.avatarVersion(),
                message.bodyMarkdown(),
                html,
                snippet,
                matchedFilenames,
                message.createdAt(),
                message.editedAt()
        );
    }

    public static SearchHitDto ofConversation(ConversationMessage message, Conversation conversation,
                                              User author, @Nullable String title, String html,
                                              @Nullable String snippet, List<String> matchedFilenames) {
        ConversationType type = conversation.type();
        return new SearchHitDto(
                message.id(),
                "conversation",
                null, null,
                true,
                conversation.id(),
                type == null ? null : type.name(),
                title,
                "/conversations/" + conversation.id() + "#m=" + message.id(),
                author.username(),
                author.displayName(),
                author.hasAvatar(),
                author.avatarVersion(),
                message.bodyMarkdown(),
                html,
                snippet,
                matchedFilenames,
                message.createdAt(),
                message.editedAt()
        );
    }
}
