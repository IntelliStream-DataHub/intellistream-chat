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

/**
 * Per-tenant domain user row backed by {@code users}. Immutable Java record for Micronaut Data JDBC —
 * zero Hibernate proxies or dirty-tracking snapshots.
 */
@MappedEntity("users")
public record User(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        String subject,
        String username,
        @Nullable String email,
        @MappedProperty("email_verified") boolean emailVerified,
        @MappedProperty("display_name") @Nullable String displayName,
        @MappedProperty("created_at") Instant createdAt,
        String theme,
        @MappedProperty("tutorial_dismissed") boolean tutorialDismissed,
        @MappedProperty("zone_id") @Nullable String zoneId,
        @MappedProperty("oidc_zone_id") @Nullable String oidcZoneId,
        @MappedProperty("detected_zone_id") @Nullable String detectedZoneId,
        @MappedProperty("hour_cycle") HourCycle hourCycle,
        @MappedProperty("date_style") DateStyle dateStyle,
        @MappedProperty("zone_prompt_dismissed") boolean zonePromptDismissed,
        @MappedProperty("notify_default") NotificationLevel notifyDefault,
        @MappedProperty("notify_dm_default") NotificationLevel notifyDmDefault,
        @MappedProperty("email_notify_enabled") boolean emailNotifyEnabled,
        @MappedProperty("email_notify_delay_minutes") @Nullable Integer emailNotifyDelayMinutes,
        @MappedProperty("email_notify_repeat_minutes") @Nullable Integer emailNotifyRepeatMinutes,
        @MappedProperty("avatar_storage_key") @Nullable String avatarStorageKey,
        @MappedProperty("avatar_content_type") @Nullable String avatarContentType,
        @MappedProperty("avatar_updated_at") @Nullable Instant avatarUpdatedAt,
        @MappedProperty("last_active_at") @Nullable Instant lastActiveAt,
        boolean admin,
        @MappedProperty("suspended_at") @Nullable Instant suspendedAt,
        @MappedProperty("suspended_by") @Nullable Long suspendedBy,
        @MappedProperty("suspension_note") @Nullable String suspensionNote
) {

    public static User createNew(Long tenantId, String subject, String username, @Nullable String email,
                                 boolean emailVerified, @Nullable String displayName, boolean admin) {
        return new User(
                null, tenantId, subject, username, email, emailVerified, displayName, Instant.now(),
                "default", false, null, null, null,
                HourCycle.AUTO, DateStyle.AUTO, false,
                NotificationLevel.MENTIONS, NotificationLevel.ALL,
                true, null, null,
                null, null, null, null,
                admin, null, null, null);
    }

    public boolean isSuspended() {
        return suspendedAt != null;
    }

    public boolean hasAvatar() {
        return avatarStorageKey != null && !avatarStorageKey.isBlank();
    }

    public long avatarVersion() {
        return avatarUpdatedAt == null ? 0L : avatarUpdatedAt.toEpochMilli();
    }

    /** Tenant-scoped rate-limiter key that never collides across workspaces or numeric usernames. */
    public String rateLimitKey() {
        return tenantId + (id != null ? ":u:" + id : ":n:" + username);
    }

    public java.time.ZoneId effectiveZone(java.time.ZoneId fallback) {
        for (String candidate : new String[]{zoneId, detectedZoneId, oidcZoneId}) {
            if (candidate != null && !candidate.isBlank()) {
                try {
                    return java.time.ZoneId.of(candidate.trim());
                } catch (java.time.DateTimeException ignored) {
                    // Try next fallback
                }
            }
        }
        return fallback != null ? fallback : java.time.ZoneId.systemDefault();
    }

    public static java.time.ZoneId zoneOrSystemDefault(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return java.time.ZoneId.systemDefault();
        }
        try {
            return java.time.ZoneId.of(raw.trim());
        } catch (java.time.DateTimeException ignored) {
            return java.time.ZoneId.systemDefault();
        }
    }
}
