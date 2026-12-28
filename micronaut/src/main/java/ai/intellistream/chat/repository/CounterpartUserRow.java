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

package ai.intellistream.chat.repository;

import io.micronaut.core.annotation.Introspected;
import io.micronaut.data.annotation.MappedProperty;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@Introspected
public record CounterpartUserRow(
        @MappedProperty("conversation_id") Long conversationId,
        @MappedProperty("user_id") Long userId,
        @MappedProperty("username") String username,
        @MappedProperty("display_name") @Nullable String displayName,
        @MappedProperty("avatar_storage_key") @Nullable String avatarStorageKey,
        @MappedProperty("avatar_updated_at") @Nullable Instant avatarUpdatedAt
) {
    public boolean hasAvatar() {
        return avatarStorageKey != null && !avatarStorageKey.isBlank();
    }

    public long avatarVersion() {
        return avatarUpdatedAt == null ? 0L : avatarUpdatedAt.toEpochMilli();
    }
}
