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

package ai.intellistream.chat.integration;

import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ChannelFileService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.UserFileService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.HtmlPreviewDto;
import ai.intellistream.chat.web.dto.MarkdownPreviewDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.SearchHitDto;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full-stack Step 5C integration test against real Postgres 18 + embedded Lucene 10.5 +
 * Micronaut Netty HTTP: raw attachment streaming, MIME sniffing, Range 206, ETag 304,
 * SVG/HTML inline-safety, Markdown/HTML previews, per-account storage quotas + credit-back,
 * channel/user file managers, avatars, branding, and Lucene ACL/filename/modifier/rename search.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttachmentsAndSearchIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:19-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static final Path TEMP_ROOT;

    static {
        POSTGRES.start();
        try {
            TEMP_ROOT = Files.createTempDirectory("ichat-mn-5c-it-");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Map<String, String> getProperties() {
        return Map.ofEntries(
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret"),
                Map.entry("ichat.attachments.dir", TEMP_ROOT.resolve("attachments").toString()),
                Map.entry("ichat.avatars.dir", TEMP_ROOT.resolve("avatars").toString()),
                Map.entry("ichat.branding.dir", TEMP_ROOT.resolve("branding").toString()),
                Map.entry("ichat.search.lucene-dir", TEMP_ROOT.resolve("lucene").toString()),
                Map.entry("ichat.search.async-indexing", "false"),
                Map.entry("ichat.write-behind.enabled", "false")
        );
    }

    @Inject EmbeddedServer server;
    @Inject @Client("/") HttpClient client;
    @Inject UserRepository users;
    @Inject UserService userService;
    @Inject ApiKeyService apiKeys;
    @Inject ChannelService channelService;
    @Inject ConversationService conversationService;
    @Inject StorageQuotaService quotas;
    @Inject MessageIndexService messageIndex;

    @AfterAll
    void cleanupTempDir() throws Exception {
        if (Files.exists(TEMP_ROOT)) {
            try (var walk = Files.walk(TEMP_ROOT)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    void attachmentsQuotasFilesAvatarsAndLuceneSearchEndToEnd() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        var alice = users.save(User.createNew(t, "sub-5c-alice", "alice5c", "alice5c@example.test", true, "Alice 5C", false));
        var bob = users.save(User.createNew(t, "sub-5c-bob", "bob5c", "bob5c@example.test", true, "Bob 5C", false));
        var admin = users.save(User.createNew(t, "sub-5c-admin", "admin5c", "admin5c@example.test", true, "Admin 5C", true));

        String aliceTok = apiKeys.create(alice, "alice-5c", 7).rawToken();
        String bobTok = apiKeys.create(bob, "bob-5c", 7).rawToken();

        var pubChan = channelService.create("pub-5c", "Public 5C", ChannelType.PUBLIC, alice, false);
        var privChan = channelService.create("priv-5c", "Private 5C", ChannelType.PRIVATE, alice, false);

        // 1. Raw Markdown attachment upload to public channel with UTF-8 + literal '+' filename + @mention caption
        byte[] mdBytes = "# Quarterly Plan\nHello @bob5c — budget details inside.\n".getBytes(StandardCharsets.UTF_8);
        var mdMsg = client.toBlocking().retrieve(
                HttpRequest.POST("/api/channels/" + pubChan.id() + "/attachments", mdBytes)
                        .contentType(MediaType.TEXT_PLAIN_TYPE)
                        .header("X-Upload-Filename", URLEncoder.encode("C++ quarterly-report.md", StandardCharsets.UTF_8).replace("+", "%20"))
                        .header("X-Upload-Caption", URLEncoder.encode("See attached report @bob5c", StandardCharsets.UTF_8).replace("+", "%20"))
                        .bearerAuth(aliceTok),
                MessageDto.class);
        assertThat(mdMsg.attachments()).hasSize(1);
        assertThat(mdMsg.mentions()).contains("bob5c");
        var mdAtt = mdMsg.attachments().getFirst();
        assertThat(mdAtt.filename()).isEqualTo("C++ quarterly-report.md");
        assertThat(mdAtt.previewKind()).isEqualTo("markdown");
        assertThat(mdAtt.previewUrl()).isEqualTo("/api/attachments/" + mdAtt.id() + "/markdown");
        assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(mdBytes.length);

        // 2. Download full + Range 206 + ETag 304
        var dlResp = client.toBlocking().exchange(
                HttpRequest.GET(mdAtt.downloadUrl()).bearerAuth(bobTok), byte[].class);
        assertThat(dlResp.code()).isEqualTo(200);
        assertThat(dlResp.body()).isEqualTo(mdBytes);
        assertThat(dlResp.header(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(dlResp.header(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;");
        String etag = dlResp.header(HttpHeaders.ETAG);
        assertThat(etag).isNotBlank();

        var notMod = client.toBlocking().exchange(
                HttpRequest.GET(mdAtt.downloadUrl()).header(HttpHeaders.IF_NONE_MATCH, etag).bearerAuth(bobTok),
                byte[].class);
        assertThat(notMod.code()).isEqualTo(304);

        var rangeResp = client.toBlocking().exchange(
                HttpRequest.GET(mdAtt.downloadUrl()).header(HttpHeaders.RANGE, "bytes=0-10").bearerAuth(bobTok),
                byte[].class);
        assertThat(rangeResp.code()).isEqualTo(206);
        assertThat(rangeResp.body()).hasSize(11);
        assertThat(new String(rangeResp.body(), StandardCharsets.UTF_8)).isEqualTo("# Quarterly");
        assertThat(rangeResp.header(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 0-10/" + mdBytes.length);

        // 3. Markdown preview renders sanitized HTML without mention decoration
        var mdPrev = client.toBlocking().retrieve(
                HttpRequest.GET(mdAtt.previewUrl()).bearerAuth(bobTok), MarkdownPreviewDto.class);
        assertThat(mdPrev.filename()).isEqualTo("C++ quarterly-report.md");
        assertThat(mdPrev.html()).contains("<h1>Quarterly Plan</h1>");
        assertThat(mdPrev.html()).doesNotContain("data-username");

        // 4. HTML attachment upload: forced application/octet-stream + attachment disposition on download,
        //    raw source available via /html preview endpoint
        byte[] htmlBytes = "<html><body><h1>Demo</h1><script>alert(1)</script></body></html>".getBytes(StandardCharsets.UTF_8);
        var htmlMsg = client.toBlocking().retrieve(
                HttpRequest.POST("/api/channels/" + privChan.id() + "/attachments", htmlBytes)
                        .contentType(MediaType.TEXT_HTML_TYPE)
                        .header("X-Upload-Filename", "secret-board.html")
                        .bearerAuth(aliceTok),
                MessageDto.class);
        var htmlAtt = htmlMsg.attachments().getFirst();
        assertThat(htmlAtt.previewKind()).isEqualTo("html");

        var htmlDl = client.toBlocking().exchange(
                HttpRequest.GET(htmlAtt.downloadUrl() + "?disposition=inline").bearerAuth(aliceTok), byte[].class);
        assertThat(htmlDl.header(HttpHeaders.CONTENT_TYPE)).startsWith("application/octet-stream");
        assertThat(htmlDl.header(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment;");

        // Non-member Bob cannot download or preview private-channel attachment (403)
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET(htmlAtt.downloadUrl()).bearerAuth(bobTok), byte[].class))
                .isInstanceOf(HttpClientResponseException.class)
                .extracting(e -> ((HttpClientResponseException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        var htmlPrev = client.toBlocking().retrieve(
                HttpRequest.GET(htmlAtt.previewUrl()).bearerAuth(aliceTok), HtmlPreviewDto.class);
        assertThat(htmlPrev.source()).contains("<h1>Demo</h1>");

        // 5. Storage quota enforcement (413 storage_quota_exceeded with numeric fields)
        long currentUsed = quotas.usageFor(alice).bytesUsed();
        quotas.setQuota(admin, alice, currentUsed + 10);
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.POST("/api/channels/" + pubChan.id() + "/attachments", new byte[32])
                        .contentType(MediaType.APPLICATION_OCTET_STREAM_TYPE)
                        .header("X-Upload-Filename", "too-big-for-quota.bin")
                        .bearerAuth(aliceTok),
                String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> {
                    var ex = (HttpClientResponseException) e;
                    assertThat(ex.getStatus().getCode()).isEqualTo(HttpStatus.REQUEST_ENTITY_TOO_LARGE.getCode());
                    String body = ex.getResponse().getBody(String.class).orElse("");
                    assertThat(body).contains("\"code\":\"storage_quota_exceeded\"");
                    assertThat(body).contains("\"quotaBytes\":" + (currentUsed + 10));
                });
        // Restore unlimited/default quota
        quotas.setQuota(admin, alice, null);

        // 6. DM attachment + ACL (non-member gets 404)
        var dm = conversationService.directBetween(alice, bob);
        byte[] dmBytes = "Direct message attachment payload".getBytes(StandardCharsets.UTF_8);
        var dmMsg = client.toBlocking().retrieve(
                HttpRequest.POST("/api/conversations/" + dm.id() + "/attachments", dmBytes)
                        .contentType(MediaType.TEXT_PLAIN_TYPE)
                        .header("X-Upload-Filename", "dm-secret-notes.txt")
                        .header("X-Upload-Caption", "DM%20payload%20for%20Bob")
                        .bearerAuth(aliceTok),
                ai.intellistream.chat.web.dto.ConversationMessageDto.class);
        assertThat(dmMsg.attachments()).hasSize(1);
        var dmAtt = dmMsg.attachments().getFirst();

        // Bob can download DM attachment
        var dmDl = client.toBlocking().exchange(
                HttpRequest.GET(dmAtt.downloadUrl()).bearerAuth(bobTok), byte[].class);
        assertThat(dmDl.body()).isEqualTo(dmBytes);

        // Admin (not a member of Alice+Bob DM) gets 404
        String adminTok = apiKeys.create(admin, "admin-5c", 7).rawToken();
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET(dmAtt.downloadUrl()).bearerAuth(adminTok), byte[].class))
                .isInstanceOf(HttpClientResponseException.class)
                .extracting(e -> ((HttpClientResponseException) e).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // 7. Channel file list & User file manager (including 32-bit page overflow guard)
        var chanFiles = client.toBlocking().retrieve(
                HttpRequest.GET("/api/channels/" + pubChan.id() + "/files?q=quarterly").bearerAuth(bobTok),
                ChannelFileService.ChannelFilePage.class);
        assertThat(chanFiles.total()).isEqualTo(1);
        assertThat(chanFiles.files().getFirst().filename()).isEqualTo("C++ quarterly-report.md");

        var overflowChanFiles = client.toBlocking().retrieve(
                HttpRequest.GET("/api/channels/" + pubChan.id() + "/files?page=50000000").bearerAuth(bobTok),
                ChannelFileService.ChannelFilePage.class);
        assertThat(overflowChanFiles.files()).isEmpty();
        assertThat(overflowChanFiles.hasMore()).isFalse();

        var myFiles = client.toBlocking().retrieve(
                HttpRequest.GET("/api/files").bearerAuth(aliceTok), UserFileService.FilePage.class);
        assertThat(myFiles.total()).isEqualTo(3);

        var overflowMyFiles = client.toBlocking().retrieve(
                HttpRequest.GET("/api/files?page=50000000").bearerAuth(aliceTok), UserFileService.FilePage.class);
        assertThat(overflowMyFiles.files()).isEmpty();
        assertThat(overflowMyFiles.hasMore()).isFalse();

        // Empty search query returns [] instead of 400
        var emptySearch = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=").bearerAuth(bobTok),
                Argument.listOf(SearchHitDto.class));
        assertThat(emptySearch).isEmpty();

        // 8. Lucene search: filename search, ACL, @mention, from:, in:#, and admin scope=all
        var byFilename = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=quarterly").bearerAuth(bobTok),
                Argument.listOf(SearchHitDto.class));
        assertThat(byFilename).hasSize(1);
        assertThat(byFilename.getFirst().id()).isEqualTo(mdMsg.id());
        assertThat(byFilename.getFirst().matchedFilenames()).isNotEmpty();
        assertThat(byFilename.getFirst().matchedFilenames().getFirst()).contains("<mark>quarterly</mark>");

        // Bob cannot see Alice's private-channel attachment in search
        var privSearchByBob = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=secret-board").bearerAuth(bobTok),
                Argument.listOf(SearchHitDto.class));
        assertThat(privSearchByBob).isEmpty();

        // Bob CAN see DM attachment in accessible search
        var dmSearchByBob = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=dm-secret-notes").bearerAuth(bobTok),
                Argument.listOf(SearchHitDto.class));
        assertThat(dmSearchByBob).hasSize(1);
        assertThat(dmSearchByBob.getFirst().scope()).isEqualTo("conversation");

        // scope=all is admin-only (403 for Bob)
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/search?q=secret-board&scope=all").bearerAuth(bobTok), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .extracting(e -> ((HttpClientResponseException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // Browser admin session CAN use scope=all to see private channel, and NEVER sees DMs
        var jdkHttp = java.net.http.HttpClient.newHttpClient();
        var adminSess = jdkHttp.send(
                java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                        + "/api/test-csrf/session-login?sub=sub-5c-admin&username=admin5c&admin=true")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        String sessionCookie = adminSess.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("SESSION=")).findFirst().orElseThrow().split(";")[0];

        var adminAllPriv = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=secret-board&scope=all").header(HttpHeaders.COOKIE, sessionCookie),
                Argument.listOf(SearchHitDto.class));
        assertThat(adminAllPriv).hasSize(1);
        assertThat(adminAllPriv.getFirst().channelId()).isEqualTo(privChan.id());

        var adminAllDm = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=dm-secret-notes&scope=all").header(HttpHeaders.COOKIE, sessionCookie),
                Argument.listOf(SearchHitDto.class));
        assertThat(adminAllDm).isEmpty();

        // 9. Delete file via UserFileRestController: tombstones, credits quota once, removes from Lucene filename search
        long usedBeforeDel = quotas.usageFor(alice).bytesUsed();
        var delResp = client.toBlocking().retrieve(
                HttpRequest.DELETE("/api/files/channel/" + mdAtt.id()).bearerAuth(aliceTok),
                Map.class);
        assertThat(delResp.get("bytesFreed")).isEqualTo(Long.toString(mdBytes.length));
        assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(usedBeforeDel - mdBytes.length);

        // Tombstoned filename no longer matches Lucene search
        var afterTombstone = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=quarterly").bearerAuth(bobTok),
                Argument.listOf(SearchHitDto.class));
        assertThat(afterTombstone).isEmpty();

        // Subsequent message delete must NOT double-credit the already-tombstoned attachment
        client.toBlocking().exchange(
                HttpRequest.DELETE("/api/messages/" + mdMsg.id()).bearerAuth(aliceTok));
        assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(usedBeforeDel - mdBytes.length);

        // 10. Username rename reindexes author messages so from:<newname> matches
        userService.upsert(t, new UserService.ClaimView(
                alice.subject(), "alice5c-renamed", alice.email(), true, "Alice Renamed", false));
        var byNewAuthor = client.toBlocking().retrieve(
                HttpRequest.GET("/api/search?q=from:alice5c-renamed").bearerAuth(bobTok),
                Argument.listOf(SearchHitDto.class));
        assertThat(byNewAuthor).isNotEmpty();

        // 11. Avatar upload + GET + ETag 304 + uniform 404 for unknown user + clear
        var img = new BufferedImage(320, 320, BufferedImage.TYPE_INT_RGB);
        var pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);
        var avUp = client.toBlocking().exchange(
                HttpRequest.POST("/api/profile/avatar", pngOut.toByteArray())
                        .contentType(MediaType.IMAGE_PNG_TYPE)
                        .bearerAuth(bobTok));
        assertThat(avUp.code()).isEqualTo(204);

        var avGet = client.toBlocking().exchange(
                HttpRequest.GET("/api/users/bob5c/avatar").bearerAuth(bobTok), byte[].class);
        assertThat(avGet.code()).isEqualTo(200);
        assertThat(avGet.header(HttpHeaders.CONTENT_TYPE)).startsWith("image/png");
        String avEtag = avGet.header(HttpHeaders.ETAG);
        assertThat(client.toBlocking().exchange(
                HttpRequest.GET("/api/users/bob5c/avatar").header(HttpHeaders.IF_NONE_MATCH, avEtag).bearerAuth(bobTok),
                byte[].class).code()).isEqualTo(304);

        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/users/nonexistent-user-xyz/avatar").bearerAuth(bobTok), byte[].class))
                .isInstanceOf(HttpClientResponseException.class)
                .extracting(e -> ((HttpClientResponseException) e).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);

        client.toBlocking().exchange(HttpRequest.DELETE("/api/profile/avatar").bearerAuth(bobTok));
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/users/bob5c/avatar").bearerAuth(bobTok), byte[].class))
                .isInstanceOf(HttpClientResponseException.class)
                .extracting(e -> ((HttpClientResponseException) e).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // 12. Branding /branding/logo anonymous 302 redirect to /img/logo.svg + /api/preview
        var logoResp = jdkHttp.send(
                java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/branding/logo"))
                        .GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(logoResp.statusCode()).isEqualTo(302);
        assertThat(logoResp.headers().firstValue("Location")).contains("/img/logo.svg");

        var preview = client.toBlocking().retrieve(
                HttpRequest.POST("/api/preview", Map.of("body", "**bold** and `code`")).bearerAuth(bobTok),
                Map.class);
        assertThat(preview.get("html").toString()).contains("<strong>bold</strong>").contains("<code>code</code>");
    }
}
