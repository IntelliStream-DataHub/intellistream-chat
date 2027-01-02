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

import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

@Serdeable
public record ConversationEvent(
        String type,
        Long conversationId,
        @Nullable String username,
        @Nullable Long messageId,
        @Nullable Long parentId,
        @Nullable ConversationMessageDto message,
        @Nullable LinkPreviewDto linkPreview
) {
    public static ConversationEvent memberAdded(Long conversationId, String username) {
        return new ConversationEvent("member-added", conversationId, username, null, null, null, null);
    }

    public static ConversationEvent memberLeft(Long conversationId, String username) {
        return new ConversationEvent("member-left", conversationId, username, null, null, null, null);
    }

    public static ConversationEvent messageUpdated(ConversationMessageDto dto) {
        return new ConversationEvent("message-updated", dto.conversationId(), null, dto.id(),
                dto.parentId(), dto, null);
    }

    public static ConversationEvent messageDeleted(Long conversationId, Long messageId, @Nullable Long parentId) {
        return new ConversationEvent("message-deleted", conversationId, null, messageId, parentId, null, null);
    }

    public static ConversationEvent linkPreview(Long conversationId, Long messageId, LinkPreviewDto preview) {
        return new ConversationEvent("link-preview", conversationId, null, messageId, null, null, preview);
    }
}
