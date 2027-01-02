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

@MappedEntity("conversations")
public record Conversation(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        ConversationType type,
        @Nullable String title,
        @MappedProperty("dm_key") @Nullable String dmKey,
        @MappedProperty("created_by") Long createdBy,
        @MappedProperty("created_at") Instant createdAt
) {

    public static Conversation createNew(Long tenantId, ConversationType type, @Nullable String title,
                                         @Nullable String dmKey, Long createdBy) {
        return new Conversation(null, tenantId, type, title, dmKey, createdBy, Instant.now());
    }

    public boolean isSelfDirect() {
        if (type != ConversationType.DIRECT || dmKey == null) {
            return false;
        }
        int colon = dmKey.indexOf(':');
        return colon > 0 && dmKey.substring(0, colon).equals(dmKey.substring(colon + 1));
    }
}
