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
public record MentionInboxItemDto(
        Long messageId,
        Long channelId,
        String channelSlug,
        String channelName,
        String authorUsername,
        @Nullable String authorDisplayName,
        String snippet,
        Instant createdAt
) {
    private static final int SNIPPET_MAX = 240;

    public static MentionInboxItemDto of(Long messageId, Long channelId,
                                         String channelSlug, String channelName,
                                         String authorUsername, @Nullable String authorDisplayName,
                                         @Nullable String body, Instant createdAt) {
        var snippet = body == null ? "" : body.replaceAll("\\s+", " ").trim();
        if (snippet.length() > SNIPPET_MAX) {
            snippet = snippet.substring(0, SNIPPET_MAX) + "…";
        }
        return new MentionInboxItemDto(messageId, channelId, channelSlug, channelName,
                authorUsername, authorDisplayName, snippet, createdAt);
    }
}
