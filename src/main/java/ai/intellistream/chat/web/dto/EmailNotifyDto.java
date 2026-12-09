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

/**
 * Raw and effective unread-email notification settings for either a single channel membership
 * (where {@code enabled}, {@code delayMinutes}, and {@code repeatMinutes} may each be {@code null}
 * to indicate inheritance from the account default) or the user's account-wide defaults (where
 * {@code delayMinutes} and {@code repeatMinutes} may be {@code null} to inherit the server default).
 */
public record EmailNotifyDto(
        Boolean enabled,
        Integer delayMinutes,
        Integer repeatMinutes,
        boolean effectiveEnabled,
        int effectiveDelayMinutes,
        int effectiveRepeatMinutes,
        int serverDefaultDelayMinutes,
        int serverDefaultRepeatMinutes,
        boolean mailConfigured) {
}
