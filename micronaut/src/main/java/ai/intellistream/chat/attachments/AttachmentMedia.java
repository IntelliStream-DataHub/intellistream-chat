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

package ai.intellistream.chat.attachments;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Media-type derivation and inline-safety rules shared by channel and DM attachments.
 */
public final class AttachmentMedia {

    private static final Set<String> AMBIGUOUS_CONTAINERS = Set.of(
            "application/octet-stream",
            "application/x-matroska",
            "application/ogg",
            "application/mp4");

    private static final Map<String, String> VIDEO_EXTENSIONS = Map.of(
            "mp4", "video/mp4",
            "m4v", "video/x-m4v",
            "mov", "video/quicktime",
            "webm", "video/webm",
            "mkv", "video/x-matroska",
            "ogv", "video/ogg",
            "3gp", "video/3gpp");

    private AttachmentMedia() {}

    public static @Nullable String videoType(@Nullable String contentType, @Nullable String filename) {
        var type = essence(contentType);
        if (type.startsWith("video/")) {
            return type;
        }
        if (type.isEmpty() || AMBIGUOUS_CONTAINERS.contains(type)) {
            return VIDEO_EXTENSIONS.get(extension(filename));
        }
        return null;
    }

    public static @Nullable String servedType(@Nullable String contentType, @Nullable String filename) {
        var video = videoType(contentType, filename);
        return video != null ? video : contentType;
    }

    public static boolean inlineSafe(@Nullable String servedType) {
        var type = essence(servedType);
        return (type.startsWith("image/") && !type.equals("image/svg+xml"))
                || type.startsWith("video/");
    }

    private static String essence(@Nullable String contentType) {
        if (contentType == null) return "";
        int semi = contentType.indexOf(';');
        var bare = semi >= 0 ? contentType.substring(0, semi) : contentType;
        return bare.strip().toLowerCase(Locale.ROOT);
    }

    private static String extension(@Nullable String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
