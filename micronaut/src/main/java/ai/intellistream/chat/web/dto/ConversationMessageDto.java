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

import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.User;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

@Serdeable
public record ConversationMessageDto(
        Long id,
        Long conversationId,
        @Nullable Long parentId,
        String authorUsername,
        @Nullable String authorDisplayName,
        boolean authorHasAvatar,
        long authorAvatarVersion,
        String bodyMarkdown,
        String bodyHtml,
        Instant createdAt,
        @Nullable Instant editedAt,
        long replyCount,
        List<String> threadParticipants,
        List<ConversationAttachmentDto> attachments,
        List<ReactionGroupDto> reactions,
        @Nullable LinkPreviewDto linkPreview
) {
    public ConversationMessageDto withLinkPreview(@Nullable LinkPreviewDto preview) {
        return new ConversationMessageDto(id, conversationId, parentId, authorUsername, authorDisplayName,
                authorHasAvatar, authorAvatarVersion, bodyMarkdown, bodyHtml, createdAt, editedAt,
                replyCount, threadParticipants, attachments, reactions, preview);
    }

    public static ConversationMessageDto from(ConversationMessage m, User author, String html) {
        return from(m, author, html, List.of(), List.of(), 0L, List.of());
    }

    public static ConversationMessageDto from(ConversationMessage m,
                                              User author,
                                              String html,
                                              List<ConversationAttachmentDto> attachments,
                                              List<ReactionGroupDto> reactions,
                                              long replyCount,
                                              List<String> threadParticipants) {
        return new ConversationMessageDto(
                m.id(),
                m.conversationId(),
                m.parentId(),
                author.username(),
                author.displayName(),
                author.hasAvatar(),
                author.avatarVersion(),
                m.bodyMarkdown(),
                html,
                m.createdAt(),
                m.editedAt(),
                replyCount,
                threadParticipants,
                attachments,
                reactions,
                null
        );
    }
}
