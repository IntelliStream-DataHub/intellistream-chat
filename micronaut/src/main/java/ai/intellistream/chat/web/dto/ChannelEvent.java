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

import ai.intellistream.chat.domain.Channel;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

@Serdeable
public record ChannelEvent(
        String type,
        Long id,
        @Nullable String slug,
        @Nullable String name,
        @Nullable String description,
        boolean archived
) {
    public static ChannelEvent updated(Channel c) {
        return of("channel-updated", c);
    }

    public static ChannelEvent archived(Channel c) {
        return of("channel-archived", c);
    }

    public static ChannelEvent unarchived(Channel c) {
        return of("channel-unarchived", c);
    }

    public static ChannelEvent deleted(Long id) {
        return new ChannelEvent("channel-deleted", id, null, null, null, false);
    }

    private static ChannelEvent of(String type, Channel c) {
        return new ChannelEvent(type, c.id(), c.slug(), c.name(), c.description(), c.isArchived());
    }
}
