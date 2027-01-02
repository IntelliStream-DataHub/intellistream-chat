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

@MappedEntity("conversation_messages")
public record ConversationMessage(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("conversation_id") Long conversationId,
        @MappedProperty("author_id") Long authorId,
        @MappedProperty("parent_id") @Nullable Long parentId,
        @MappedProperty("body_markdown") String bodyMarkdown,
        @MappedProperty("created_at") Instant createdAt,
        @MappedProperty("edited_at") @Nullable Instant editedAt
) {

    public static ConversationMessage createNew(Long tenantId, Long conversationId, Long authorId,
                                                String bodyMarkdown, @Nullable Long parentId) {
        return new ConversationMessage(null, tenantId, conversationId, authorId, parentId,
                bodyMarkdown, Instant.now(), null);
    }

    public boolean isThreadReply() {
        return parentId != null;
    }
}
