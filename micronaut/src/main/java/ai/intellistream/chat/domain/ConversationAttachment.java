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

@MappedEntity("conversation_attachments")
public record ConversationAttachment(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("conversation_message_id") Long conversationMessageId,
        String filename,
        @MappedProperty("content_type") String contentType,
        @MappedProperty("size_bytes") long sizeBytes,
        @MappedProperty("storage_key") String storageKey,
        @MappedProperty("created_at") Instant createdAt,
        @MappedProperty("deleted_at") @Nullable Instant deletedAt,
        @MappedProperty("deleted_by") @Nullable Long deletedBy,
        @MappedProperty("deleted_by_username") @Nullable String deletedByUsername
) {

    public static ConversationAttachment createNew(Long tenantId, Long conversationMessageId, String filename,
                                                   String contentType, long sizeBytes, String storageKey) {
        return new ConversationAttachment(null, tenantId, conversationMessageId, filename, contentType,
                sizeBytes, storageKey, Instant.now(), null, null, null);
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }
}
