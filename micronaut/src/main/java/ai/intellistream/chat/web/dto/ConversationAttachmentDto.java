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

import ai.intellistream.chat.attachments.AttachmentMedia;
import ai.intellistream.chat.attachments.PreviewableAttachments;
import ai.intellistream.chat.domain.ConversationAttachment;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@Serdeable
public record ConversationAttachmentDto(
        Long id,
        String filename,
        String contentType,
        long sizeBytes,
        @Nullable String downloadUrl,
        @Nullable String previewUrl,
        @Nullable String previewKind,
        Instant createdAt,
        @Nullable Instant deletedAt,
        @Nullable String deletedBy,
        @Nullable String videoType
) {
    public static ConversationAttachmentDto from(long conversationId, ConversationAttachment a) {
        boolean gone = a.isDeleted();
        var kind = gone ? null : PreviewableAttachments.kindOf(a.filename(), a.contentType());
        return new ConversationAttachmentDto(
                a.id(),
                a.filename(),
                a.contentType(),
                a.sizeBytes(),
                gone ? null : "/api/conversations/" + conversationId + "/attachments/" + a.id() + "/download",
                kind == null ? null : "/api/conversations/" + conversationId + "/attachments/" + a.id() + "/" + kind.slug(),
                kind == null ? null : kind.slug(),
                a.createdAt(),
                a.deletedAt(),
                gone ? a.deletedByUsername() : null,
                gone ? null : AttachmentMedia.videoType(a.contentType(), a.filename()));
    }
}
