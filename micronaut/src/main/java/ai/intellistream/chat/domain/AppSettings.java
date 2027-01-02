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

@MappedEntity("app_settings")
public record AppSettings(
        @Id @MappedProperty("tenant_id") Long tenantId,
        String title,
        @MappedProperty("logo_path") @Nullable String logoPath,
        @MappedProperty("logo_content_type") @Nullable String logoContentType,
        @MappedProperty("logo_updated_at") @Nullable Instant logoUpdatedAt,
        @MappedProperty("expose_user_emails") boolean exposeUserEmails,
        @MappedProperty("channel_creation") ChannelCreationPolicy channelCreation,
        @MappedProperty("allow_public_secrets") boolean allowPublicSecrets,
        @MappedProperty("updated_at") Instant updatedAt
) {

    public static final String DEFAULT_TITLE = "IntelliStream Chat";

    public static AppSettings createDefault(Long tenantId, @Nullable String title) {
        String resolved = (title == null || title.isBlank()) ? DEFAULT_TITLE : title.trim();
        return new AppSettings(tenantId, resolved, null, null, null,
                true, ChannelCreationPolicy.EVERYONE, true, Instant.now());
    }

    public boolean hasCustomLogo() {
        return logoPath != null && !logoPath.isBlank();
    }

    public long logoVersion() {
        return logoUpdatedAt == null ? 0L : logoUpdatedAt.toEpochMilli();
    }
}
