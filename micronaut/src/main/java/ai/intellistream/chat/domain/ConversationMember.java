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

package ai.intellistream.chat.domain;

import io.micronaut.data.annotation.GeneratedValue;
import io.micronaut.data.annotation.Id;
import io.micronaut.data.annotation.MappedEntity;
import io.micronaut.data.annotation.MappedProperty;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@MappedEntity("conversation_members")
public record ConversationMember(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("conversation_id") Long conversationId,
        @MappedProperty("user_id") Long userId,
        @MappedProperty("joined_at") Instant joinedAt,
        @MappedProperty("last_read_at") @Nullable Instant lastReadAt,
        @MappedProperty("notify_level") NotificationLevel notifyLevel,
        @MappedProperty("last_email_notified_at") @Nullable Instant lastEmailNotifiedAt,
        @MappedProperty("last_email_message_at") @Nullable Instant lastEmailMessageAt
) {

    public static ConversationMember createNew(Long tenantId, Long conversationId, Long userId) {
        return new ConversationMember(null, tenantId, conversationId, userId, Instant.now(),
                null, NotificationLevel.DEFAULT, null, null);
    }

    public NotificationLevel effectiveNotifyLevel(NotificationLevel accountDmDefault) {
        NotificationLevel raw = notifyLevel == null ? NotificationLevel.DEFAULT : notifyLevel;
        return raw.resolvedAgainst(accountDmDefault);
    }
}
