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
public record ChannelFileRow(
        Long id,
        String filename,
        @MappedProperty("content_type") String contentType,
        @MappedProperty("size_bytes") long sizeBytes,
        @MappedProperty("created_at") Instant createdAt,
        @MappedProperty("message_id") Long messageId,
        @MappedProperty("parent_id") @Nullable Long parentId,
        @MappedProperty("uploader_username") String uploaderUsername,
        @MappedProperty("uploader_display_name") @Nullable String uploaderDisplayName,
        @MappedProperty("uploader_avatar_key") @Nullable String uploaderAvatarKey,
        @MappedProperty("uploader_avatar_updated_at") @Nullable Instant uploaderAvatarUpdatedAt
) {}
