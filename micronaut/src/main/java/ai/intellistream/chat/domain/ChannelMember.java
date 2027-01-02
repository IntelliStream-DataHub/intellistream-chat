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

import io.micronaut.data.annotation.GeneratedValue;
import io.micronaut.data.annotation.Id;
import io.micronaut.data.annotation.MappedEntity;
import io.micronaut.data.annotation.MappedProperty;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@MappedEntity("channel_members")
public record ChannelMember(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("channel_id") Long channelId,
        @MappedProperty("user_id") Long userId,
        ChannelRole role,
        @MappedProperty("joined_at") Instant joinedAt,
        @MappedProperty("notify_level") NotificationLevel notifyLevel,
        boolean favourite,
        @MappedProperty("email_notify_enabled") @Nullable Boolean emailNotifyEnabled,
        @MappedProperty("email_notify_delay_minutes") @Nullable Integer emailNotifyDelayMinutes,
        @MappedProperty("email_notify_repeat_minutes") @Nullable Integer emailNotifyRepeatMinutes,
        @MappedProperty("last_email_notified_at") @Nullable Instant lastEmailNotifiedAt,
        @MappedProperty("last_email_message_at") @Nullable Instant lastEmailMessageAt
) {

    public static ChannelMember createNew(Long tenantId, Long channelId, Long userId, ChannelRole role) {
        return new ChannelMember(null, tenantId, channelId, userId, role, Instant.now(),
                NotificationLevel.DEFAULT, false, null, null, null, null, null);
    }

    public NotificationLevel effectiveNotifyLevel(NotificationLevel accountDefault) {
        NotificationLevel raw = notifyLevel == null ? NotificationLevel.DEFAULT : notifyLevel;
        return raw.resolvedAgainst(accountDefault);
    }

    public boolean effectiveEmailNotifyEnabled(boolean accountDefaultEnabled) {
        return emailNotifyEnabled != null ? emailNotifyEnabled : accountDefaultEnabled;
    }

    public int effectiveEmailNotifyDelayMinutes(@Nullable Integer accountDefaultDelay, int serverDefault) {
        if (emailNotifyDelayMinutes != null) return emailNotifyDelayMinutes;
        return accountDefaultDelay != null ? accountDefaultDelay : serverDefault;
    }

    public int effectiveEmailNotifyRepeatMinutes(@Nullable Integer accountDefaultRepeat, int serverDefault) {
        if (emailNotifyRepeatMinutes != null) return emailNotifyRepeatMinutes;
        return accountDefaultRepeat != null ? accountDefaultRepeat : serverDefault;
    }
}
