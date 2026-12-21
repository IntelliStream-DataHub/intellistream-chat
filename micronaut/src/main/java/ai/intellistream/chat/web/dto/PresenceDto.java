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

import ai.intellistream.chat.domain.PresenceKind;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * Wire DTO matching Spring's {@code PresenceDto} and {@code static/js/presence.js} verbatim:
 * {@code online} is strictly {@code kind == PresenceKind.ACTIVE}, and no {@code manual} flag is
 * leaked so users who choose to appear offline are indistinguishable from truly offline users.
 */
@Serdeable
public record PresenceDto(
        String username,
        boolean online,
        PresenceKind kind,
        @Nullable String statusEmoji,
        @Nullable String statusText,
        @Nullable Instant statusClearAt
) {}
