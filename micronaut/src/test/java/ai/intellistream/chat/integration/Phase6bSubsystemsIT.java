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

import ai.intellistream.chat.calls.CallEndReason;
import ai.intellistream.chat.calls.CallMedia;
import ai.intellistream.chat.calls.CallProperties;
import ai.intellistream.chat.calls.CallRegistry;
import ai.intellistream.chat.calls.CallService;
import ai.intellistream.chat.cleanup.CleanupProperties;
import ai.intellistream.chat.cleanup.CleanupTasks;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.SecretAudience;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.mail.MailDelivery;
import ai.intellistream.chat.mail.MailProperties;
import ai.intellistream.chat.mail.UnreadEmailNotificationService;
import ai.intellistream.chat.moderation.AuditService;
import ai.intellistream.chat.moderation.BanService;
import ai.intellistream.chat.moderation.MessageModerationService;
import ai.intellistream.chat.moderation.RetentionPurgeScheduler;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.secretshare.SecretCodec;
import ai.intellistream.chat.secretshare.SecretShareService;
import ai.intellistream.chat.secretshare.SecretShareSweeper;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.SessionProbeController;
import ai.intellistream.chat.web.dto.AboutDto;
import ai.intellistream.chat.web.dto.CreateSecretRequest;
import ai.intellistream.chat.web.dto.IceConfigDto;
import ai.intellistream.chat.ws.CallWsAppHandler;
import ai.intellistream.chat.ws.WsClient;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.websocket.WebSocketSession;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Phase6bSubsystemsIT implements TestPropertyProvider {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:19-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static final Path TEMP_ROOT = createTempRoot();

    private static Path createTempRoot() {
        try {
            Path dir = Files.createTempDirectory("ichat-mn-6b-it-");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
                } catch (Exception ignored) {}
            }));
            return dir;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Map<String, String> getProperties() {
        if (!POSTGRES.isRunning()) {
            POSTGRES.start();
        }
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
    @Inject EmbeddedServer server;
    @Inject UserService userService;
    @Inject UserRepository userRepo;
    @Inject ApiKeyService apiKeys;
    @Inject ChannelService channelService;
    @Inject ConversationService conversationService;
    @Inject MessageService messageService;
    @Inject MessageRepository messageRepo;
    @Inject ChannelMemberRepository channelMemberRepo;
    @Inject ConversationMemberRepository convMemberRepo;
    @Inject AppSettingsService appSettings;
    @Inject MarkdownRenderer markdown;
    @Inject WsHub wsHub;
    @Inject JdbcOperations jdbc;
    @Inject SynchronousTransactionManager<Connection> txManager;
    @Inject BanService banService;
    @Inject SuspensionRegistry suspensions;
    @Inject MessageModerationService moderationService;
    @Inject RetentionPurgeScheduler retentionPurge;
    @Inject AuditService auditService;
    @Inject SecretShareSweeper secretSweeper;
    @Inject MailProperties mailProperties;
    @Inject UnreadEmailNotificationService unreadEmailService;
    @Inject CleanupProperties cleanupProperties;
    @Inject CleanupTasks cleanupTasks;
    @Inject JsonMapper jsonMapper;

    @Test
    void moderationSecretsCallsMcpAboutSessionAndApiDocsEndToEnd() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        var admin = userService.upsert(t, new UserService.ClaimView("sub-admin-6b", "admin6b", "admin6b@example.com", true, "Admin 6B", true));
        var bob = userService.upsert(t, new UserService.ClaimView("sub-bob-6b", "bob6b", "bob6b@example.com", true, "Bob 6B", false));
        var carol = userService.upsert(t, new UserService.ClaimView("sub-carol-6b", "carol6b", "carol6b@example.com", true, "Carol 6B", false));

        String adminTok = apiKeys.create(admin, "admin-6b", 7).rawToken();
        String bobTok = apiKeys.create(bob, "bob-6b", 7).rawToken();
        String carolTok = apiKeys.create(carol, "carol-6b", 7).rawToken();

        // 1. Session probe (anonymous + authenticated)
        var anonSession = client.toBlocking().retrieve(
                HttpRequest.GET("/api/session"), SessionProbeController.SessionInfo.class);
        assertThat(anonSession.authenticated()).isFalse();
        assertThat(anonSession.username()).isNull();

        var authedSession = client.toBlocking().retrieve(
                HttpRequest.GET("/api/session").bearerAuth(bobTok), SessionProbeController.SessionInfo.class);
        assertThat(authedSession.authenticated()).isTrue();
        assertThat(authedSession.username()).isEqualTo("bob6b");

        // 2. About (non-admin / API key omits server & components; admin browser session includes them)
        var bobAbout = client.toBlocking().retrieve(
                HttpRequest.GET("/api/about").bearerAuth(bobTok), AboutDto.class);
        assertThat(bobAbout.name()).isNotBlank();
        assertThat(bobAbout.server()).isNull();
        assertThat(bobAbout.components()).isNull();

        var adminKeyAbout = client.toBlocking().retrieve(
                HttpRequest.GET("/api/about").bearerAuth(adminTok), AboutDto.class);
        assertThat(adminKeyAbout.server()).isNull();

        var loginResp = client.toBlocking().exchange(
                HttpRequest.GET("/api/test-csrf/session-login?sub=sub-admin-6b&username=admin6b&admin=true"),
                String.class);
        String sessionCookie = loginResp.getHeaders().getAll(HttpHeaders.SET_COOKIE).stream()
                .filter(c -> c.startsWith("SESSION="))
                .map(c -> c.split(";", 2)[0])
                .findFirst().orElseThrow();
        var adminAbout = client.toBlocking().retrieve(
                HttpRequest.GET("/api/about").header(HttpHeaders.COOKIE, sessionCookie), AboutDto.class);
        assertThat(adminAbout.server()).isNotNull();
        assertThat(adminAbout.components()).anySatisfy(c -> assertThat(c.name()).isEqualTo("Micronaut"));
        assertThat(adminAbout.components()).anySatisfy(c -> {
            assertThat(c.name()).isEqualTo("PostgreSQL");
            assertThat(c.version()).isNotBlank();
        });

        // 3. OpenAPI spec + ETag 304 (no XSRF-TOKEN cookie on public-cached spec!) + GET /api-docs HTML
        var specRes = client.toBlocking().exchange(HttpRequest.GET("/openapi.yaml"), String.class);
        assertThat(specRes.code()).isEqualTo(200);
        assertThat(specRes.body()).contains("openapi:");
        assertThat(specRes.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .noneMatch(c -> c.startsWith("XSRF-TOKEN="));
        String etag = specRes.getHeaders().get(HttpHeaders.ETAG);
        assertThat(etag).isNotBlank();
        var notModified = client.toBlocking().exchange(
                HttpRequest.GET("/openapi.yaml").header(HttpHeaders.IF_NONE_MATCH, etag), String.class);
        assertThat(notModified.code()).isEqualTo(304);

        var docsPage = client.toBlocking().exchange(HttpRequest.GET("/api-docs"), String.class);
        assertThat(docsPage.code()).isEqualTo(200);
        assertThat(docsPage.body()).contains("redoc.standalone.js").contains("api-docs.bundle.min.js");
        assertThat(docsPage.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .noneMatch(c -> c.startsWith("XSRF-TOKEN="));

        // Verify YAML mail subject placeholder wasn't truncated by an unquoted '#' comment
        assertThat(mailProperties.getSubject()).isEqualTo("[{app}] {count} unread in #{channel}");

        // 4. Calls ICE (unconfigured returns available=false)
        var ice = client.toBlocking().retrieve(
                HttpRequest.GET("/api/calls/ice").bearerAuth(bobTok), IceConfigDto.class);
        assertThat(ice.available()).isFalse();

        // 5. MCP Streamable HTTP JSON-RPC 2.0
        var chan = channelService.create("mcp-room", "MCP Room", ChannelType.PUBLIC, admin, true);
        channelService.join(chan, bob);

        var initRes = client.toBlocking().exchange(
                HttpRequest.POST("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE).bearerAuth(bobTok),
                String.class);
        assertThat(initRes.code()).isEqualTo(200);
        assertThat(initRes.body()).contains("\"id\":1").contains("\"protocolVersion\":\"2025-06-18\"");

        var listToolsRes = client.toBlocking().retrieve(
                HttpRequest.POST("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE).bearerAuth(bobTok),
                String.class);
        assertThat(listToolsRes).contains("\"send_channel_message\"").contains("\"whoami\"");

        var sendToolRes = client.toBlocking().retrieve(
                HttpRequest.POST("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"send_channel_message\",\"arguments\":{\"channel_name\":\"mcp-room\",\"body\":\"Hello from MCP!\"}}}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE).bearerAuth(bobTok),
                String.class);
        JsonNode sendJson = jsonMapper.readValue(sendToolRes, JsonNode.class);
        assertThat(sendJson.get("result").get("isError").getBooleanValue()).isFalse();
        assertThat(sendJson.get("result").get("content").get(0).get("text").getStringValue())
                .contains("mcp-room");

        // Notification returns 202 Accepted
        var notifRes = client.toBlocking().exchange(
                HttpRequest.POST("/mcp", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE).bearerAuth(bobTok),
                String.class);
        assertThat(notifRes.code()).isEqualTo(202);

        // GET /mcp -> 405, DELETE /mcp -> 204
        assertThatThrownBy(() -> client.toBlocking().exchange(HttpRequest.GET("/mcp").bearerAuth(bobTok), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(405));
        assertThat(client.toBlocking().exchange(HttpRequest.DELETE("/mcp").bearerAuth(bobTok), String.class).code())
                .isEqualTo(204);

        // Overflowing BigDecimal integer (1e25) must be rejected instead of silently truncating
        var overflowRes = client.toBlocking().retrieve(
                HttpRequest.POST("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"send_channel_message\",\"arguments\":{\"channel_id\":1e25,\"body\":\"overflow\"}}}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE).bearerAuth(bobTok),
                String.class);
        JsonNode overflowJson = jsonMapper.readValue(overflowRes, JsonNode.class);
        assertThat(overflowJson.get("result").get("isError").getBooleanValue()).isTrue();

        // 6. One-time secrets: create -> anonymous status/open (no CSRF!) -> second open 410 GONE -> sweep
        byte[] rawPayload = new byte[SecretCodec.PAYLOAD_OVERHEAD + 8];
        rawPayload[0] = SecretCodec.PAYLOAD_VERSION;
        byte[] rawVerifier = new byte[SecretCodec.VERIFIER_BYTES];
        rawVerifier[0] = 77;
        String encPayload = SecretCodec.encode(rawPayload);
        String encVerifier = SecretCodec.encode(rawVerifier);

        var created = client.toBlocking().retrieve(
                HttpRequest.POST("/api/secrets", new CreateSecretRequest(
                        encPayload, encVerifier, "Prod token", 3600L, SecretAudience.ANYONE))
                        .bearerAuth(adminTok),
                SecretShareService.Created.class);
        assertThat(SecretCodec.isPublicId(created.publicId())).isTrue();

        // Anonymous status without CSRF succeeds
        var statusRes = client.toBlocking().retrieve(
                HttpRequest.POST("/api/secrets/" + created.publicId() + "/status",
                        "{\"verifier\":\"" + encVerifier + "\"}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE),
                Map.class);
        assertThat(statusRes.get("creatorName")).isEqualTo("Admin 6B");
        assertThat(statusRes.get("signedIn")).isEqualTo(Boolean.FALSE);

        // Anonymous open returns payload once
        var openRes = client.toBlocking().retrieve(
                HttpRequest.POST("/api/secrets/" + created.publicId() + "/open",
                        "{\"verifier\":\"" + encVerifier + "\"}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE),
                Map.class);
        assertThat(openRes.get("payload")).isEqualTo(encPayload);

        // Second open returns 410 GONE
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.POST("/api/secrets/" + created.publicId() + "/open",
                        "{\"verifier\":\"" + encVerifier + "\"}")
                        .contentType(MediaType.APPLICATION_JSON_TYPE),
                String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(410));

        assertThat(secretSweeper.sweep(Instant.now().plusSeconds(40 * 86400L)).rowsDeleted())
                .isGreaterThanOrEqualTo(1);

        // 7. Moderation: soft-delete, restore, retention purge (including thread replies), and ban
        channelService.join(chan, carol);
        var m1 = messageService.post(chan, carol, "Carol message 1");
        var replyByBob = messageService.replyInThread(m1.id(), bob, "Bob live reply");
        int softDeleted = moderationService.deleteAllByAuthor(admin, carol);
        assertThat(softDeleted).isEqualTo(1);
        assertThat(messageRepo.findLiveById(m1.id())).isEmpty();

        // Retention purge must SKIP parent m1 while it has a live child reply
        assertThat(retentionPurge.purgeDeletedBefore(Instant.now().plusSeconds(60))).isZero();
        assertThat(messageRepo.findByIdIncludingDeleted(m1.id())).isPresent();

        int restored = moderationService.restoreAllByAuthor(admin, carol);
        assertThat(restored).isEqualTo(1);
        assertThat(messageRepo.findLiveById(m1.id())).isPresent();

        // Soft-delete both parent and reply -> retention purge cascades both cleanly
        moderationService.deleteOne(admin, m1.id());
        moderationService.deleteOne(admin, replyByBob.id());
        int purged = retentionPurge.purgeDeletedBefore(Instant.now().plusSeconds(60));
        assertThat(purged).isGreaterThanOrEqualTo(1);
        assertThat(messageRepo.findByIdIncludingDeleted(m1.id())).isEmpty();
        assertThat(messageRepo.findByIdIncludingDeleted(replyByBob.id())).isEmpty();

        // Admin cannot suspend themselves
        assertThatThrownBy(() -> banService.suspend(admin, admin, "nope"))
                .isInstanceOf(PublicBadRequestException.class);

        // Suspend carol -> registry updated, carol's API key revoked (401/403), audit recorded
        var banRes = banService.suspend(admin, carol, "spamming");
        assertThat(banRes.user().isSuspended()).isTrue();
        assertThat(suspensions.isSuspended(carol.id())).isTrue();
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/api/about").bearerAuth(carolTok), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isIn(401, 403));

        banService.unsuspend(admin, carol);
        assertThat(suspensions.isSuspended(carol.id())).isFalse();
        assertThat(auditService.recent(t, 20, 0)).isNotEmpty();

        // Unread email service disabled returns 0 cleanly
        assertThat(unreadEmailService.sendDueNotifications(Instant.now())).isEqualTo(0);

        // 8. UnreadEmailNotificationService real Postgres 18 SQL test (channel + self-DM)
        userRepo.updateNotifyDefault(bob.id(), NotificationLevel.ALL);
        userRepo.updateEmailNotifyDefault(bob.id(), true, 1, 60);
        var selfDm = conversationService.directBetween(bob, bob);
        var selfMsg = conversationService.post(selfDm, bob, "Agent finished task");
        var chanMsg = messageService.post(chan, admin, "Please review PR #42");
        Instant backdated = Instant.now().minusSeconds(600);
        txManager.executeWrite(status -> {
            jdbc.prepareStatement("UPDATE messages SET created_at = ? WHERE id = ?", ps -> {
                ps.setTimestamp(1, java.sql.Timestamp.from(backdated));
                ps.setLong(2, chanMsg.id());
                ps.executeUpdate();
                return null;
            });
            jdbc.prepareStatement("UPDATE channel_members SET joined_at = ? WHERE channel_id = ? AND user_id = ?", ps -> {
                ps.setTimestamp(1, java.sql.Timestamp.from(backdated.minusSeconds(60)));
                ps.setLong(2, chan.id());
                ps.setLong(3, bob.id());
                ps.executeUpdate();
                return null;
            });
            jdbc.prepareStatement("UPDATE conversation_messages SET created_at = ? WHERE id = ?", ps -> {
                ps.setTimestamp(1, java.sql.Timestamp.from(backdated));
                ps.setLong(2, selfMsg.id());
                ps.executeUpdate();
                return null;
            });
            return null;
        });
        var enabledMailProps = new MailProperties();
        enabledMailProps.setEnabled(true);
        enabledMailProps.setHost("localhost");
        enabledMailProps.setFrom("chat@example.com");
        enabledMailProps.setBaseUrl("https://chat.example.com");
        var mockDelivery = mock(MailDelivery.class);
        when(mockDelivery.isAvailable()).thenReturn(true);
        var activeEmailSvc = new UnreadEmailNotificationService(
                channelMemberRepo, convMemberRepo, jdbc, appSettings,
                enabledMailProps, mockDelivery, txManager, "UTC");
        int emailsSent = activeEmailSvc.sendDueNotifications(Instant.now());
        assertThat(emailsSent).isEqualTo(2);
        verify(mockDelivery, times(2)).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        // Watermarks stamped -> immediate re-run sends 0
        assertThat(activeEmailSvc.sendDueNotifications(Instant.now())).isEqualTo(0);

        // 9. CallService + CallWsAppHandler + CallEvent real WebSocket wire serialization + DM archive
        var dm = conversationService.directBetween(admin, bob);
        var adminFrames = new LinkedBlockingQueue<String>();
        var bobFrames = new LinkedBlockingQueue<String>();
        var wsHttp = java.net.http.HttpClient.newHttpClient();
        var wsUri = URI.create("ws://localhost:" + server.getPort() + "/ws");
        var adminWs = connectWs(wsHttp, wsUri, adminTok, adminFrames);
        var bobWs = connectWs(wsHttp, wsUri, bobTok, bobFrames);
        try {
            adminWs.sendText("{\"op\":\"sub\",\"id\":\"c1\",\"dest\":\"/user/queue/calls\",\"ack\":true}", true).join();
            bobWs.sendText("{\"op\":\"sub\",\"id\":\"c2\",\"dest\":\"/user/queue/calls\",\"ack\":true}", true).join();
            assertThat(awaitFrame(adminFrames, "\"op\":\"ack\"")).isNotNull();
            assertThat(awaitFrame(bobFrames, "\"op\":\"ack\"")).isNotNull();

            // Live /ws route into CallWsAppHandler when TURN is unconfigured -> failed/UNAVAILABLE over wire
            adminWs.sendText("{\"op\":\"send\",\"dest\":\"/app/calls/invite\",\"body\":{\"conversationId\":"
                    + dm.id() + ",\"media\":\"audio\"}}", true).join();
            String unavail = awaitFrame(adminFrames, "\"UNAVAILABLE\"");
            assertThat(unavail).contains("\"type\":\"failed\"").doesNotContain("\"payload\":null");

            // Configured CallWsAppHandler + CallEvent (invite, ringing, accepted, signal w/ JsonNode, ended) over real WS
            var callProps = new CallProperties();
            callProps.setTurnUrls(List.of("turn:127.0.0.1:3478?transport=udp"));
            callProps.setTurnSecret("test-secret");
            var callRegistry = new CallRegistry();
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                var callSvc = new CallService(callRegistry, callProps, conversationService, userService, markdown, wsHub, exec);
                var callHandler = new CallWsAppHandler(callSvc, new ai.intellistream.chat.security.RateLimiter(true), wsHub);
                WebSocketSession adminSess = mock(WebSocketSession.class);
                when(adminSess.getId()).thenReturn("sess-admin-6b");
                WebSocketSession bobSess = mock(WebSocketSession.class);
                when(bobSess.getId()).thenReturn("sess-bob-6b");
                var adminClient = new WsClient(adminSess, null, admin, Instant.now());
                var bobClient = new WsClient(bobSess, null, bob, Instant.now());

                callHandler.handle(adminClient, "/app/calls/invite",
                        jsonMapper.readValue("{\"conversationId\":" + dm.id() + ",\"media\":\"audio\"}", JsonNode.class));
                String inviteFrame = awaitFrame(bobFrames, "\"type\":\"invite\"");
                assertThat(inviteFrame).contains("\"peer\":\"admin6b\"").doesNotContain("\"reason\":null");
                assertThat(awaitFrame(adminFrames, "\"type\":\"ringing\"")).contains("\"peer\":\"bob6b\"");

                var ringing = callRegistry.current(admin.id()).orElseThrow();
                callHandler.handle(bobClient, "/app/calls/" + ringing.id() + "/accept", null);
                assertThat(awaitFrame(adminFrames, "\"type\":\"accepted\"")).contains("\"callId\":\"" + ringing.id() + "\"");

                callHandler.handle(adminClient, "/app/calls/" + ringing.id() + "/signal",
                        jsonMapper.readValue("{\"kind\":\"candidate\",\"payload\":{\"candidate\":\"cand:1\",\"sdpMid\":\"0\"}}", JsonNode.class));
                String sigFrame = awaitFrame(bobFrames, "\"type\":\"signal\"");
                assertThat(sigFrame).contains("\"signalKind\":\"candidate\"").contains("\"candidate\":\"cand:1\"");

                callHandler.handle(adminClient, "/app/calls/" + ringing.id() + "/hangup", null);
                assertThat(awaitFrame(bobFrames, "\"type\":\"ended\"")).contains("\"reason\":\"HANGUP\"");
                assertThat(conversationService.recent(dm, admin, 10))
                        .anySatisfy(m -> assertThat(m.bodyMarkdown()).contains("_Call · "));
            }
        } finally {
            adminWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            bobWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            wsHttp.close();
        }

        // 10. CleanupTasks orphan file sweep + Lucene reconcile
        Path attachDir = TEMP_ROOT.resolve("attachments");
        Files.createDirectories(attachDir);
        Path orphan = attachDir.resolve("orphan-test-key");
        Files.writeString(orphan, "stale");
        Files.setLastModifiedTime(orphan, FileTime.from(Instant.now().minusSeconds(48 * 3600L)));
        cleanupTasks.reconcileSearchIndex();
        cleanupTasks.reconcileConversationSearchIndex();
        cleanupTasks.sweepOrphanFiles(); // dry-run default keeps file
        assertThat(Files.exists(orphan)).isTrue();
    }

    private static WebSocket connectWs(java.net.http.HttpClient http, URI uri, String bearerToken,
                                       BlockingQueue<String> frames) {
        return http.newWebSocketBuilder()
                .header("Authorization", "Bearer " + bearerToken)
                .header("Origin", "http://localhost:" + uri.getPort())
                .buildAsync(uri, new WebSocket.Listener() {
                    private final StringBuilder buf = new StringBuilder();
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buf.append(data);
                        if (last) {
                            frames.offer(buf.toString());
                            buf.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }
                }).join();
    }

    private static String awaitFrame(BlockingQueue<String> frames, String needle) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            String f = frames.poll(200, TimeUnit.MILLISECONDS);
            if (f != null && f.contains(needle)) {
                return f;
            }
        }
        throw new AssertionError("Timed out waiting for WS frame containing " + needle);
    }
}
