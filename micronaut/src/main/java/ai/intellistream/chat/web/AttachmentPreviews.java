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

package ai.intellistream.chat.web;

import ai.intellistream.chat.attachments.PreviewableAttachments;
import ai.intellistream.chat.attachments.PreviewableAttachments.Kind;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.web.dto.HtmlPreviewDto;
import ai.intellistream.chat.web.dto.MarkdownPreviewDto;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class AttachmentPreviews {

    private AttachmentPreviews() {}

    static MarkdownPreviewDto markdown(String filename, String contentType, Path path,
                                       MarkdownRenderer markdown) throws IOException {
        var source = read(filename, contentType, path, Kind.MARKDOWN);
        return new MarkdownPreviewDto(filename, markdown.renderDocument(source.text()), source.truncated());
    }

    static HtmlPreviewDto html(String filename, String contentType, Path path) throws IOException {
        var source = read(filename, contentType, path, Kind.HTML);
        return new HtmlPreviewDto(filename, source.text(), source.truncated());
    }

    private static PreviewableAttachments.Source read(String filename, String contentType, Path path,
                                                      Kind expected) throws IOException {
        if (PreviewableAttachments.kindOf(filename, contentType) != expected) {
            throw new PublicBadRequestException("That file can't be shown as a " + expected.slug() + " document.");
        }
        if (!Files.isRegularFile(path)) {
            throw new ResourceNotFoundException("attachment bytes missing: " + filename);
        }
        return PreviewableAttachments.read(path, expected.maxChars());
    }
}
