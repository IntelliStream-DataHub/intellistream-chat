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
import ai.intellistream.chat.domain.ChannelType;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@Serdeable
public record ChannelDto(
        Long id,
        String slug,
        String name,
        @Nullable String description,
        ChannelType type,
        Instant createdAt,
        boolean archived,
        @Nullable Instant archivedAt,
        @Nullable String archivedBy
) {
    public static ChannelDto from(Channel c) {
        return new ChannelDto(c.id(), c.slug(), c.name(), c.description(), c.type(),
                c.createdAt(), c.isArchived(), c.archivedAt(), c.archivedByUsername());
    }
}
