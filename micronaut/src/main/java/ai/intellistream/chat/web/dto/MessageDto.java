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

import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

@Serdeable
public record MessageDto(
        Long id,
        Long channelId,
        @Nullable Long parentId,
        String authorUsername,
        @Nullable String authorDisplayName,
        boolean authorHasAvatar,
        long authorAvatarVersion,
        String bodyMarkdown,
        String bodyHtml,
        Instant createdAt,
        @Nullable Instant editedAt,
        List<AttachmentDto> attachments,
        List<ReactionGroupDto> reactions,
        long replyCount,
        List<String> mentions,
        @Nullable PollDto poll,
        List<String> threadParticipants,
        @Nullable Instant pinnedAt,
        @Nullable String pinnedByUsername,
        @Nullable LinkPreviewDto linkPreview
) {
    public static MessageDto from(Message message, User author, String html) {
        return from(message, author, html, List.of(), List.of(), 0L, List.of(), null, null);
    }

    public static MessageDto from(Message message,
                                  User author,
                                  String html,
                                  List<AttachmentDto> attachments,
                                  List<ReactionGroupDto> reactions,
                                  long replyCount,
                                  List<String> mentions,
                                  @Nullable PollDto poll,
                                  @Nullable String pinnedByUsername) {
        return new MessageDto(
                message.id(),
                message.channelId(),
                message.parentId(),
                author.username(),
                author.displayName(),
                author.hasAvatar(),
                author.avatarVersion(),
                message.bodyMarkdown(),
                html,
                message.createdAt(),
                message.editedAt(),
                attachments,
                reactions,
                replyCount,
                mentions,
                poll,
                List.of(),
                message.pinnedAt(),
                pinnedByUsername,
                null
        );
    }

    public MessageDto withThreadParticipants(List<String> participants) {
        return new MessageDto(id, channelId, parentId, authorUsername, authorDisplayName,
                authorHasAvatar, authorAvatarVersion, bodyMarkdown, bodyHtml, createdAt, editedAt,
                attachments, reactions, replyCount, mentions, poll,
                participants == null ? List.of() : List.copyOf(participants),
                pinnedAt, pinnedByUsername, linkPreview);
    }

    public MessageDto withLinkPreview(@Nullable LinkPreviewDto preview) {
        return new MessageDto(id, channelId, parentId, authorUsername, authorDisplayName,
                authorHasAvatar, authorAvatarVersion, bodyMarkdown, bodyHtml, createdAt, editedAt,
                attachments, reactions, replyCount, mentions, poll, threadParticipants,
                pinnedAt, pinnedByUsername, preview);
    }
}
