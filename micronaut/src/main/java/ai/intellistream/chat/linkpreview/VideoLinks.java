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

package ai.intellistream.chat.linkpreview;

import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.util.regex.Pattern;

public final class VideoLinks {

    @Serdeable
    public record VideoRef(String provider, String embedUrl, @Nullable String orientation) {
        public boolean isVertical() {
            return "vertical".equals(orientation);
        }
    }

    private static final String YT_HOST = "(?:www\\.|m\\.|music\\.)?youtube\\.com";
    private static final Pattern YT_WATCH = Pattern.compile(
            "^https?://" + YT_HOST + "/watch\\?(?:[^#]*&)?v=([A-Za-z0-9_-]{6,20})");
    private static final Pattern YT_BE = Pattern.compile(
            "^https?://(?:www\\.)?youtu\\.be/([A-Za-z0-9_-]{6,20})");
    private static final Pattern YT_EMBED = Pattern.compile(
            "^https?://" + YT_HOST + "/embed/([A-Za-z0-9_-]{6,20})");
    private static final Pattern YT_SHORTS = Pattern.compile(
            "^https?://" + YT_HOST + "/shorts/([A-Za-z0-9_-]{6,20})");
    private static final Pattern VIMEO = Pattern.compile(
            "^https?://(?:www\\.)?vimeo\\.com/(?:video/)?(\\d{6,12})");

    private VideoLinks() {}

    public static @Nullable VideoRef of(@Nullable String url) {
        if (url == null || url.isEmpty()) return null;
        var shorts = match(url, YT_SHORTS);
        if (shorts != null) {
            return new VideoRef("YouTube", "https://www.youtube-nocookie.com/embed/" + shorts, "vertical");
        }
        var yt = match(url, YT_WATCH, YT_BE, YT_EMBED);
        if (yt != null) {
            return new VideoRef("YouTube", "https://www.youtube-nocookie.com/embed/" + yt, null);
        }
        var vimeo = match(url, VIMEO);
        if (vimeo != null) {
            return new VideoRef("Vimeo", "https://player.vimeo.com/video/" + vimeo, null);
        }
        return null;
    }

    public static boolean isVideo(@Nullable String url) {
        return of(url) != null;
    }

    private static @Nullable String match(String url, Pattern... patterns) {
        for (var p : patterns) {
            var m = p.matcher(url);
            if (m.find()) return m.group(1);
        }
        return null;
    }
}
