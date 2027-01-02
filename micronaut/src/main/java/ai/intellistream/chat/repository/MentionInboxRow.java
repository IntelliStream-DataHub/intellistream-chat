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
public record MentionInboxRow(
        @MappedProperty("message_id") Long messageId,
        @MappedProperty("channel_id") Long channelId,
        @MappedProperty("channel_slug") String channelSlug,
        @MappedProperty("channel_name") String channelName,
        @MappedProperty("author_username") String authorUsername,
        @MappedProperty("author_display_name") @Nullable String authorDisplayName,
        @MappedProperty("body_markdown") String bodyMarkdown,
        @MappedProperty("created_at") Instant createdAt
) {}
