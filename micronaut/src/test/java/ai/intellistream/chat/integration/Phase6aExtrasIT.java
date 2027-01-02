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
import ai.intellistream.chat.domain.LinkPreview;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.linkpreview.LinkUrls;
import ai.intellistream.chat.repository.LinkPreviewRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.slash.ReminderScheduler;
import ai.intellistream.chat.web.dto.CastVoteRequest;
import ai.intellistream.chat.web.dto.EditMessageRequest;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.PollDto;
import ai.intellistream.chat.web.dto.SendMessageRequest;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full-stack Phase 6A integration test against real Postgres 18:
 * slash commands (/help, /poll, /remind + ReminderScheduler DM delivery, unknown command rejection),
 * poll creation/voting/option-freeze-after-vote/unvoting, cached link preview decoration & image
 * serving + video-only fallback, and rich-paste HTML-to-Markdown conversion.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Phase6aExtrasIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:18-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static final Path TEMP_ROOT;

    static {
        POSTGRES.start();
        try {
            TEMP_ROOT = Files.createTempDirectory("ichat-mn-6a-it-");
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
                Map.entry("ichat.link-previews.dir", TEMP_ROOT.resolve("link-previews").toString()),
                Map.entry("ichat.search.async-indexing", "false"),
                Map.entry("ichat.write-behind.enabled", "false")
        );
    }

    @Inject @Client("/") HttpClient client;
    @Inject UserRepository users;
    @Inject ApiKeyService apiKeys;
    @Inject ChannelService channelService;
    @Inject ConversationService conversationService;
    @Inject ReminderScheduler reminderScheduler;
    @Inject LinkPreviewRepository linkPreviewRepo;

    @AfterAll
    void cleanup() throws Exception {
        if (Files.exists(TEMP_ROOT)) {
            try (var walk = Files.walk(TEMP_ROOT)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    void pollsSlashCommandsRemindersLinkPreviewsAndPasteEndToEnd() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        var alice = users.save(User.createNew(t, "sub-6a-alice", "alice6a", "alice6a@example.test", true, "Alice 6A", false));
        var bob = users.save(User.createNew(t, "sub-6a-bob", "bob6a", "bob6a@example.test", true, "Bob 6A", false));
        String aliceTok = apiKeys.create(alice, "alice-6a", 7).rawToken();
        String bobTok = apiKeys.create(bob, "bob-6a", 7).rawToken();

        var chan = channelService.create("extras-6a", "Extras", ChannelType.PUBLIC, alice, false);
        channelService.join(chan, bob);

        // 1. Unknown slash command rejected with 400 (never posted as a message)
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.POST("/api/channels/" + chan.id() + "/messages",
                        new SendMessageRequest("/nosuchcommand hello")).bearerAuth(aliceTok),
                String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(400));

        // 2. /poll creation (including @mention preservation), voting, editing freeze after votes, unvoting
        var pollMsg = client.toBlocking().retrieve(
                HttpRequest.POST("/api/channels/" + chan.id() + "/messages",
                        new SendMessageRequest("/poll Best DB @bob6a? | Postgres | SQLite")).bearerAuth(aliceTok),
                MessageDto.class);
        assertThat(pollMsg.poll()).isNotNull();
        assertThat(pollMsg.poll().question()).isEqualTo("Best DB @bob6a?");
        assertThat(pollMsg.poll().options()).hasSize(2);
        assertThat(pollMsg.mentions()).contains("bob6a");
        long pollId = pollMsg.poll().id();
        long opt0 = pollMsg.poll().options().get(0).id();
        long opt1 = pollMsg.poll().options().get(1).id();

        // Edit options BEFORE any vote -> succeeds
        var editedBeforeVote = client.toBlocking().retrieve(
                HttpRequest.PATCH("/api/messages/" + pollMsg.id(),
                        new EditMessageRequest("/poll Best RDBMS? | PostgreSQL | SQLite | DuckDB")).bearerAuth(aliceTok),
                MessageDto.class);
        assertThat(editedBeforeVote.poll()).isNotNull();
        assertThat(editedBeforeVote.poll().question()).isEqualTo("Best RDBMS?");
        assertThat(editedBeforeVote.poll().options()).hasSize(3);
        long newOpt0 = editedBeforeVote.poll().options().get(0).id();

        // Cast vote
        var voted = client.toBlocking().retrieve(
                HttpRequest.POST("/api/polls/" + pollId + "/vote", new CastVoteRequest(newOpt0)).bearerAuth(bobTok),
                PollDto.class);
        assertThat(voted.totalVoters()).isEqualTo(1);
        assertThat(voted.myVoteOptionId()).isEqualTo(newOpt0);

        // Editing options AFTER a vote -> 400 refused
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.PATCH("/api/messages/" + pollMsg.id(),
                        new EditMessageRequest("/poll Best RDBMS? | OnlyA | OnlyB")).bearerAuth(aliceTok),
                String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(400));

        // Remove vote
        var unvoted = client.toBlocking().retrieve(
                HttpRequest.DELETE("/api/polls/" + pollId + "/vote").bearerAuth(bobTok),
                PollDto.class);
        assertThat(unvoted.totalVoters()).isEqualTo(0);
        assertThat(unvoted.myVoteOptionId()).isNull();

        // 3. /remind + ReminderScheduler delivery to DM
        var remindResp = client.toBlocking().exchange(
                HttpRequest.POST("/api/channels/" + chan.id() + "/messages",
                        new SendMessageRequest("/remind @bob6a in 1m to check release notes")).bearerAuth(aliceTok),
                String.class);
        assertThat(remindResp.code()).isIn(200, 204);

        int fired = reminderScheduler.runOnce(Instant.now().plusSeconds(120));
        assertThat(fired).isEqualTo(1);
        var dm = conversationService.directBetween(alice, bob);
        var dmMsgs = conversationService.recent(dm, bob, 10);
        assertThat(dmMsgs).anySatisfy(m -> assertThat(m.bodyMarkdown()).contains("check release notes"));

        // 4. Link preview decoration (cached row + image endpoint + video-only fallback)
        String demoUrl = "https://example.org/micronaut-5-release";
        String imgKey = "11111111-2222-3333-4444-555555555555";
        Files.createDirectories(TEMP_ROOT.resolve("link-previews"));
        byte[] fakePng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        Files.write(TEMP_ROOT.resolve("link-previews").resolve(imgKey), fakePng);
        linkPreviewRepo.upsert(t, LinkUrls.hash(demoUrl), demoUrl, LinkPreview.Status.FETCHED,
                "Micronaut 5 Release", "Fast AOT framework", "Example Org",
                imgKey, "image/png", Instant.now(), Instant.now());

        client.toBlocking().retrieve(
                HttpRequest.POST("/api/channels/" + chan.id() + "/messages",
                        new SendMessageRequest("Read " + demoUrl)).bearerAuth(aliceTok),
                MessageDto.class);
        client.toBlocking().retrieve(
                HttpRequest.POST("/api/channels/" + chan.id() + "/messages",
                        new SendMessageRequest("Watch https://youtu.be/dQw4w9WgXcQ")).bearerAuth(aliceTok),
                MessageDto.class);

        var history = client.toBlocking().retrieve(
                HttpRequest.GET("/api/channels/" + chan.id() + "/messages").bearerAuth(bobTok),
                Argument.listOf(MessageDto.class));
        assertThat(history).anySatisfy(m -> {
            assertThat(m.linkPreview()).isNotNull();
            assertThat(m.linkPreview().title()).isEqualTo("Micronaut 5 Release");
            assertThat(m.linkPreview().imageUrl()).isEqualTo("/api/link-previews/images/" + imgKey);
        });
        assertThat(history).anySatisfy(m -> {
            assertThat(m.linkPreview()).isNotNull();
            assertThat(m.linkPreview().video()).isNotNull();
            assertThat(m.linkPreview().video().provider()).isEqualTo("YouTube");
        });

        var imgResp = client.toBlocking().exchange(
                HttpRequest.GET("/api/link-previews/images/" + imgKey).bearerAuth(bobTok), byte[].class);
        assertThat(imgResp.code()).isEqualTo(200);
        assertThat(imgResp.body()).isEqualTo(fakePng);

        // 5. Rich paste HTML -> Markdown conversion + body bounds & malformed JSON guard
        var pasteResp = client.toBlocking().retrieve(
                HttpRequest.POST("/api/paste/markdown", Map.of("html", "<p>Hello <b>Micronaut</b></p>"))
                        .bearerAuth(aliceTok),
                Map.class);
        assertThat(pasteResp.get("convert")).isEqualTo(Boolean.TRUE);
        assertThat(pasteResp.get("markdown").toString()).contains("**Micronaut**");

        var malformedPaste = client.toBlocking().retrieve(
                HttpRequest.POST("/api/paste/markdown", "{not-json").contentType(io.micronaut.http.MediaType.APPLICATION_JSON)
                        .bearerAuth(aliceTok),
                Map.class);
        assertThat(malformedPaste.get("convert")).isEqualTo(Boolean.FALSE);
        assertThat(malformedPaste.get("markdown")).isNull();

        String oversizeHtml = "{\"html\":\"" + "a".repeat(2_000_000) + "\"}";
        var oversizePaste = client.toBlocking().retrieve(
                HttpRequest.POST("/api/paste/markdown", oversizeHtml).contentType(io.micronaut.http.MediaType.APPLICATION_JSON)
                        .bearerAuth(aliceTok),
                Map.class);
        assertThat(oversizePaste.get("convert")).isEqualTo(Boolean.FALSE);
        assertThat(oversizePaste.get("markdown")).isNull();
    }
}
