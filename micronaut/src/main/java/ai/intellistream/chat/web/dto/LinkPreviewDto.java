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

import ai.intellistream.chat.domain.LinkPreview;
import ai.intellistream.chat.linkpreview.VideoLinks;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

@Serdeable
public record LinkPreviewDto(
        String url,
        @Nullable String title,
        @Nullable String description,
        @Nullable String siteName,
        @Nullable String imageUrl,
        VideoLinks.@Nullable VideoRef video
) {
    public static final String IMAGE_PATH = "/api/link-previews/images/";

    public static LinkPreviewDto from(LinkPreview p) {
        return new LinkPreviewDto(
                p.url(),
                p.title(),
                p.description(),
                p.siteName(),
                p.hasImage() ? IMAGE_PATH + p.imageKey() : null,
                VideoLinks.of(p.url()));
    }

    public static @Nullable LinkPreviewDto videoOnly(String url) {
        var video = VideoLinks.of(url);
        return video == null ? null : new LinkPreviewDto(url, null, null, null, null, video);
    }

    public boolean isRenderable() {
        return video != null || (url != null && title != null);
    }
}
