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

@MappedEntity("link_previews")
public record LinkPreview(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("url_hash") String urlHash,
        String url,
        Status status,
        @Nullable String title,
        @Nullable String description,
        @MappedProperty("site_name") @Nullable String siteName,
        @MappedProperty("image_key") @Nullable String imageKey,
        @MappedProperty("image_content_type") @Nullable String imageContentType,
        @MappedProperty("fetched_at") Instant fetchedAt,
        @MappedProperty("last_seen_at") Instant lastSeenAt
) {
    public enum Status {
        FETCHED,
        EMPTY,
        FAILED
    }

    public boolean isShowable() {
        return status == Status.FETCHED && title != null && !title.isBlank();
    }

    public boolean hasImage() {
        return imageKey != null && !imageKey.isBlank();
    }
}
