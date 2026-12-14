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

import ai.intellistream.chat.domain.Attachment;
import ai.intellistream.chat.domain.ConversationAttachment;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationAttachmentService;
import ai.intellistream.chat.service.ConversationReactionService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Download headers for channel and conversation attachments: only raster images and video keep
 * their media type; active/non-inline types are forced to {@code application/octet-stream} so they
 * cannot be loaded as same-origin subresources, while preview endpoints still see the stored type.
 */
class UploadPartsTest {

    @TempDir
    Path dir;

    /**
     * The one non-inline type that keeps its own: the client shows image attachments through
     * {@code <img>}, which will not decode an SVG served as anything else. It still never opens
     * as a document.
     */
    @org.junit.jupiter.api.Test
    void svgKeepsItsTypeButIsNeverInline() {
        var body = new ByteArrayResource("<svg/>".getBytes(StandardCharsets.UTF_8));
        for (var disp : new String[] { null, "attachment", "inline" }) {
            var response = UploadParts.fileResponse(body, "pic.svg", "image/svg+xml", disp, "\"etag-1\"");
            assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.parseMediaType("image/svg+xml"));
            assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;");
            assertThat(response.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "app.js,     text/javascript",
            "app.js,     application/javascript",
            "page.html,  text/html",
            "style.css,  text/css",
            "doc.xhtml,  application/xhtml+xml",
            "data.xml,   application/xml",
            "feed.xml,   text/xml",
            "notes.md,   text/markdown",
            "spec.pdf,   application/pdf",
            "readme.txt, text/plain",
    })
    void nonInlineTypesAreServedAsOctetStreamWithAttachmentDisposition(String filename, String storedType) {
        var body = new ByteArrayResource("payload".getBytes(StandardCharsets.UTF_8));
        for (var disp : new String[] { null, "attachment", "inline" }) {
            var response = UploadParts.fileResponse(body, filename, storedType, disp, "\"etag-1\"");
            assertThat(response.getHeaders().getContentType())
                    .as("Content-Type for %s (%s, disp=%s)", filename, storedType, disp)
                    .isEqualTo(MediaType.APPLICATION_OCTET_STREAM);
            assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                    .startsWith("attachment;");
            assertThat(response.getHeaders().getFirst("X-Content-Type-Options"))
                    .isEqualTo("nosniff");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "photo.png,  image/png,               image/png",
            "photo.jpg,  image/jpeg,              image/jpeg",
            "photo.webp, image/webp,              image/webp",
            "clip.mp4,   video/mp4,               video/mp4",
            "clip.webm,  application/x-matroska,  video/webm",
    })
    void inlineSafeImagesAndVideosKeepTheirServedType(String filename, String storedType, String expectedType) {
        var body = new ByteArrayResource("bytes".getBytes(StandardCharsets.UTF_8));

        var inlineResp = UploadParts.fileResponse(body, filename, storedType, "inline", "\"etag-2\"");
        assertThat(inlineResp.getHeaders().getContentType()).isEqualTo(MediaType.parseMediaType(expectedType));
        assertThat(inlineResp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("inline;");

        var downloadResp = UploadParts.fileResponse(body, filename, storedType, null, "\"etag-2\"");
        assertThat(downloadResp.getHeaders().getContentType()).isEqualTo(MediaType.parseMediaType(expectedType));
        assertThat(downloadResp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;");
    }

    @Test
    void channelAndConversationDownloadsForceOctetStreamWhilePreviewsKeepStoredType() throws Exception {
        var alice = new User("kc-alice", "alice", "alice@example.test", "Alice");
        Principal principal = () -> "alice";
        var currentUser = mock(CurrentUser.class);
        when(currentUser.resolve(any(Principal.class))).thenReturn(alice);
        var mentions = mock(MentionService.class);
        when(mentions.resolvedUsernames(anyString())).thenReturn(Set.of());
        var markdown = new MarkdownRenderer(mentions);

        var jsFile = dir.resolve("evil.js");
        Files.writeString(jsFile, "alert(1)");
        var mdFile = dir.resolve("notes.md");
        Files.writeString(mdFile, "# Hello <script>alert(1)</script>");

        var channelAttachments = mock(AttachmentService.class);
        var channelJs = new Attachment(null, "evil.js", "text/javascript", 8L, "k-js");
        var channelMd = new Attachment(null, "notes.md", "text/markdown", 32L, "k-md");
        when(channelAttachments.requireForDownload(1L, alice)).thenReturn(channelJs);
        when(channelAttachments.resolve(channelJs)).thenReturn(jsFile);
        when(channelAttachments.requireForDownload(2L, alice)).thenReturn(channelMd);
        when(channelAttachments.resolve(channelMd)).thenReturn(mdFile);

        var channelController = new AttachmentRestController(
                channelAttachments, mock(ChannelService.class), markdown, currentUser,
                mock(SimpMessagingTemplate.class), new RateLimiter(), mock(LinkPreviews.class));

        var chDownload = channelController.download(1L, "inline", null, principal);
        assertThat(chDownload.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_OCTET_STREAM);
        assertThat(chDownload.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;");
        assertThat(chDownload.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

        // Preview still reads the stored text/markdown type and returns sanitised HTML.
        var chPreview = channelController.markdownPreview(2L, principal);
        assertThat(chPreview.html()).contains("<h1>Hello").doesNotContain("<script");

        var convAttachments = mock(ConversationAttachmentService.class);
        var convSvg = new ConversationAttachment(null, "page.html", "text/html", 8L, "k-html");
        var convMd = new ConversationAttachment(null, "notes.md", "text/markdown", 32L, "k-cmd");
        when(convAttachments.requireForDownload(10L, 1L, alice)).thenReturn(convSvg);
        when(convAttachments.resolve(convSvg)).thenReturn(jsFile);
        when(convAttachments.requireForDownload(10L, 2L, alice)).thenReturn(convMd);
        when(convAttachments.resolve(convMd)).thenReturn(mdFile);

        var convController = new ConversationRestController(
                mock(ConversationService.class), mock(UserService.class), currentUser, markdown,
                convAttachments, mock(ConversationReactionService.class), mock(SimpMessagingTemplate.class),
                new RateLimiter(), mock(StorageQuotaService.class), mock(ConversationAlertPublisher.class),
                mock(LinkPreviews.class));

        var dmDownload = convController.downloadAttachment(10L, 1L, "inline", null, principal);
        assertThat(dmDownload.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_OCTET_STREAM);
        assertThat(dmDownload.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;");
        assertThat(dmDownload.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");

        var dmPreview = convController.attachmentMarkdown(10L, 2L, principal);
        assertThat(dmPreview.html()).contains("<h1>Hello").doesNotContain("<script");
    }
}
