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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Classifies and reads previewable uploaded documents (Markdown and HTML).
 */
public final class PreviewableAttachments {

    public static final int MAX_MARKDOWN_CHARS = 128 * 1024;
    public static final int MAX_HTML_CHARS = 512 * 1024;

    private static final Set<String> MARKDOWN_TYPES =
            Set.of("text/markdown", "text/x-markdown", "text/x-web-markdown");
    private static final Set<String> MARKDOWN_SUFFIXES = Set.of(".md", ".markdown");
    private static final Set<String> HTML_TYPES = Set.of("text/html", "application/xhtml+xml");
    private static final Set<String> HTML_SUFFIXES = Set.of(".html", ".htm", ".xhtml");

    private PreviewableAttachments() {}

    public enum Kind {
        MARKDOWN("markdown", MAX_MARKDOWN_CHARS),
        HTML("html", MAX_HTML_CHARS);

        private final String slug;
        private final int maxChars;

        Kind(String slug, int maxChars) {
            this.slug = slug;
            this.maxChars = maxChars;
        }

        public String slug() {
            return slug;
        }

        public int maxChars() {
            return maxChars;
        }
    }

    public static @Nullable Kind kindOf(@Nullable String filename, @Nullable String contentType) {
        var type = bareType(contentType);
        if (MARKDOWN_TYPES.contains(type)) return Kind.MARKDOWN;
        if (HTML_TYPES.contains(type)) return Kind.HTML;
        var textish = type.isEmpty() || type.startsWith("text/");
        if (!textish) return null;
        if (hasSuffix(filename, MARKDOWN_SUFFIXES)) return Kind.MARKDOWN;
        if (hasSuffix(filename, HTML_SUFFIXES)) return Kind.HTML;
        return null;
    }

    private static String bareType(@Nullable String contentType) {
        if (contentType == null) return "";
        var semi = contentType.indexOf(';');
        var bare = semi < 0 ? contentType : contentType.substring(0, semi);
        return bare.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean hasSuffix(@Nullable String filename, Set<String> suffixes) {
        if (filename == null) return false;
        var name = filename.trim().toLowerCase(Locale.ROOT);
        return suffixes.stream().anyMatch(name::endsWith);
    }

    public static Source read(Path path, int maxChars) throws IOException {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        var text = new StringBuilder();
        try (var reader = new InputStreamReader(new BufferedInputStream(Files.newInputStream(path)), decoder)) {
            var buf = new char[8 * 1024];
            int n;
            // Read up to maxChars + 2 so a leading BOM stripped below never hides a real truncation.
            while (text.length() <= maxChars + 1 && (n = reader.read(buf)) != -1) {
                text.append(buf, 0, n);
            }
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text.deleteCharAt(0);
        var truncated = text.length() > maxChars;
        if (truncated) {
            text.setLength(Math.max(0, maxChars));
            if (!text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
                text.setLength(text.length() - 1);
            }
        }
        return new Source(text.toString(), truncated);
    }

    public record Source(String text, boolean truncated) {}
}
