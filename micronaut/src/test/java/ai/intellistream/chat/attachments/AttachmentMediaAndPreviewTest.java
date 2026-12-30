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

import ai.intellistream.chat.security.StorageQuotaExceededException;
import ai.intellistream.chat.security.UploadTooLargeException;
import ai.intellistream.chat.service.AttachmentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AttachmentMediaAndPreviewTest {

    @Test
    void videoTypeInlineSafetyAndSvgPolicy() {
        assertThat(AttachmentMedia.videoType("application/x-matroska", "clip.webm")).isEqualTo("video/webm");
        assertThat(AttachmentMedia.videoType("application/pdf", "clip.mp4")).isNull();
        assertThat(AttachmentMedia.servedType("application/x-matroska", "clip.webm")).isEqualTo("video/webm");

        assertThat(AttachmentMedia.inlineSafe("image/png")).isTrue();
        assertThat(AttachmentMedia.inlineSafe("video/mp4")).isTrue();
        assertThat(AttachmentMedia.inlineSafe("image/svg+xml")).isFalse();
        assertThat(AttachmentMedia.inlineSafe("text/html")).isFalse();
        assertThat(AttachmentMedia.inlineSafe("application/pdf")).isFalse();
    }

    @Test
    void previewableClassificationAndCappedRead(@TempDir Path tempDir) throws Exception {
        assertThat(PreviewableAttachments.kindOf("notes.md", "text/plain"))
                .isEqualTo(PreviewableAttachments.Kind.MARKDOWN);
        assertThat(PreviewableAttachments.kindOf("page.html", "text/html"))
                .isEqualTo(PreviewableAttachments.Kind.HTML);
        assertThat(PreviewableAttachments.kindOf("report.md", "application/zip"))
                .isNull();

        Path md = tempDir.resolve("doc.md");
        Files.writeString(md, "\uFEFF# Title\nBody text here", StandardCharsets.UTF_8);
        var src = PreviewableAttachments.read(md, 10);
        assertThat(src.truncated()).isTrue();
        assertThat(src.text()).isEqualTo("# Title\nBo");
    }

    @Test
    void streamToFileCleansUpOnCapOrQuotaTrip(@TempDir Path tempDir) {
        Path capFile = tempDir.resolve("cap.bin");
        assertThatThrownBy(() -> AttachmentBytes.streamToFile(
                new ByteArrayInputStream(new byte[200]), capFile, 100))
                .isInstanceOf(UploadTooLargeException.class);
        assertThat(capFile).doesNotExist();

        Path quotaFile = tempDir.resolve("quota.bin");
        var allowance = new AttachmentBytes.Allowance(100, 60);
        assertThatThrownBy(() -> AttachmentBytes.streamToFile(
                new ByteArrayInputStream(new byte[50]), quotaFile, AttachmentBytes.NO_PER_FILE_CAP, allowance))
                .isInstanceOf(StorageQuotaExceededException.class);
        assertThat(quotaFile).doesNotExist();
    }

    @Test
    void sanitizeFilenameStripsTraversalAndControlChars() {
        assertThat(AttachmentService.sanitizeFilename("../../etc/passwd")).isEqualTo("passwd");
        assertThat(AttachmentService.sanitizeFilename("C:\\temp\\a\u0000b.txt")).isEqualTo("ab.txt");
        assertThat(AttachmentService.sanitizeFilename("..")).isEqualTo("file");
    }
}
