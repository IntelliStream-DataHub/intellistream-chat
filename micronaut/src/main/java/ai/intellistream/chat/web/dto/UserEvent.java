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

@Serdeable
public record UserEvent(
        String type,
        String username,
        long avatarVersion
) {
    public static UserEvent avatarUpdated(String username, long avatarVersion) {
        return new UserEvent("avatar-updated", username, avatarVersion);
    }

    public static UserEvent avatarRemoved(String username) {
        return new UserEvent("avatar-removed", username, 0L);
    }
}
