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

import java.time.Instant;

@Serdeable
public record SavedMessageDto(
        Long saveId,
        Instant savedAt,
        String kind,
        Long messageId,
        @Nullable Long channelId,
        @Nullable String channelName,
        boolean channelArchived,
        boolean channelPrivate,
        @Nullable Long conversationId,
        @Nullable String conversationTitle,
        @Nullable String url,
        @Nullable String authorUsername,
        @Nullable String authorDisplayName,
        @Nullable Instant createdAt,
        @Nullable Instant editedAt,
        @Nullable String bodyHtml,
        boolean readable
) {
    public static SavedMessageDto unreadableChannelSave(Long saveId, Instant savedAt, Long messageId,
                                                        Long channelId, String channelName) {
        return new SavedMessageDto(saveId, savedAt, "channel", messageId, channelId, channelName,
                false, true, null, null, null, null, null, null, null, null, false);
    }

    public static SavedMessageDto unreadableConversationSave(Long saveId, Instant savedAt,
                                                             Long messageId, Long conversationId) {
        return new SavedMessageDto(saveId, savedAt, "conversation", messageId, null, null,
                false, false, conversationId, null, null, null, null, null, null, null, false);
    }
}
