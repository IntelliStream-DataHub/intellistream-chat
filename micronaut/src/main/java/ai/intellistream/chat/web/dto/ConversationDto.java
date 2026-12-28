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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

@Serdeable
public record ConversationDto(
        Long id,
        ConversationType type,
        @Nullable String title,
        @Nullable String otherUsername,
        @Nullable String otherDisplayName,
        boolean otherHasAvatar,
        long otherAvatarVersion,
        long unreadCount,
        NotificationLevel notifyLevel
) {
    public static final String SELF_TITLE = "You";

    public static ConversationDto of(Conversation conversation, @Nullable User other) {
        return of(conversation, other, 0L, NotificationLevel.DEFAULT);
    }

    public static ConversationDto of(Conversation conversation, @Nullable User other, long unreadCount) {
        return of(conversation, other, unreadCount, NotificationLevel.DEFAULT);
    }

    public static ConversationDto of(Conversation conversation, @Nullable User other, long unreadCount,
                                     @Nullable NotificationLevel notifyLevel) {
        var level = notifyLevel == null ? NotificationLevel.DEFAULT : notifyLevel;
        if (conversation.isSelfDirect()) {
            return new ConversationDto(
                    conversation.id(),
                    conversation.type(),
                    SELF_TITLE,
                    other == null ? null : other.username(),
                    other == null ? null : other.displayName(),
                    other != null && other.hasAvatar(),
                    other == null ? 0L : other.avatarVersion(),
                    unreadCount,
                    level
            );
        }
        if (conversation.type() == ConversationType.DIRECT && other != null) {
            return new ConversationDto(
                    conversation.id(),
                    conversation.type(),
                    other.displayName() == null ? other.username() : other.displayName(),
                    other.username(),
                    other.displayName(),
                    other.hasAvatar(),
                    other.avatarVersion(),
                    unreadCount,
                    level
            );
        }
        return new ConversationDto(
                conversation.id(),
                conversation.type(),
                conversation.title(),
                null, null, false, 0L,
                unreadCount,
                level
        );
    }
}
