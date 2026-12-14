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

import io.micronaut.data.annotation.Id;
import io.micronaut.data.annotation.MappedEntity;
import io.micronaut.data.annotation.MappedProperty;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@MappedEntity("user_presence")
public record UserPresence(
        @Id @MappedProperty("user_id") Long userId,
        @MappedProperty("status_emoji") @Nullable String statusEmoji,
        @MappedProperty("status_text") @Nullable String statusText,
        @MappedProperty("status_clear_at") @Nullable Instant statusClearAt,
        @MappedProperty("manual_status_kind") @Nullable PresenceKind manualKind,
        @MappedProperty("updated_at") Instant updatedAt
) {}
