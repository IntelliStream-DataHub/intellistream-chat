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

/**
 * Per-channel unread-email preference update. Any {@code null} field inherits the user's account
 * default; non-null minute values must be within {@code 1..1440} (1 minute to 24 hours).
 */
public record SetChannelEmailNotifyRequest(
        Boolean enabled,
        @Min(1) @Max(1440) Integer delayMinutes,
        @Min(1) @Max(1440) Integer repeatMinutes) {
}
