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

@Serdeable
public record MessageEvent(
        String type,
        Long id,
        Long channelId,
        @Nullable Long parentId,
        @Nullable MessageDto message,
        @Nullable PollDto poll,
        @Nullable String clientId,
        @Nullable LinkPreviewDto linkPreview
) {
    public static MessageEvent created(MessageDto m) {
        return created(m, null);
    }

    public static MessageEvent created(MessageDto m, @Nullable String clientId) {
        return new MessageEvent("created", m.id(), m.channelId(), m.parentId(), m, null, clientId, null);
    }

    public static MessageEvent updated(MessageDto m) {
        return new MessageEvent("updated", m.id(), m.channelId(), m.parentId(), m, null, null, null);
    }

    public static MessageEvent deleted(Long id, Long channelId, @Nullable Long parentId) {
        return new MessageEvent("deleted", id, channelId, parentId, null, null, null, null);
    }

    public static MessageEvent pollVote(Long messageId, Long channelId, PollDto poll) {
        return new MessageEvent("poll-vote", messageId, channelId, null, null, poll, null, null);
    }

    public static MessageEvent linkPreview(Long messageId, Long channelId, LinkPreviewDto preview) {
        return new MessageEvent("link-preview", messageId, channelId, null, null, null, null, preview);
    }
}
