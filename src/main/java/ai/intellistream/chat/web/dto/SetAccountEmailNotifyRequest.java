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

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Account-wide unread-email default update. {@code null} for either minute field inherits the
 * server default ({@code ichat.mail.default-unread-delay-minutes} / {@code default-repeat-delay-minutes});
 * non-null values must be within {@code 1..1440} (1 minute to 24 hours).
 */
public record SetAccountEmailNotifyRequest(
        @NotNull Boolean enabled,
        @Min(1) @Max(1440) Integer delayMinutes,
        @Min(1) @Max(1440) Integer repeatMinutes) {
}
