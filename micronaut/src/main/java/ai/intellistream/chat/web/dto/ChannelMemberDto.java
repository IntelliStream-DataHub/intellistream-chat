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

import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.User;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@Serdeable
public record ChannelMemberDto(
        String username,
        @Nullable String displayName,
        boolean hasAvatar,
        long avatarVersion,
        ChannelRole role,
        boolean admin,
        Instant joinedAt
) {
    public static ChannelMemberDto from(ChannelMember m, User u) {
        return new ChannelMemberDto(
                u.username(),
                u.displayName(),
                u.hasAvatar(),
                u.avatarVersion(),
                m.role(),
                u.admin(),
                m.joinedAt()
        );
    }
}
