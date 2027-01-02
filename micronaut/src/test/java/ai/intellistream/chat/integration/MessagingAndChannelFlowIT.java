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

import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.DirectNoticeService;
import ai.intellistream.chat.service.SidebarService;
import ai.intellistream.chat.web.dto.ChannelDto;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.json.JsonMapper;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full-stack Step 5B integration test against real PostgreSQL 18 + live Micronaut Netty HTTP & WS:
 * verifies Long-as-String JSON serialization, channel lifecycle & access control, write-behind
 * WebSocket messaging, live subscription revocation, mentions/inbox, reactions/pins/threads/saves/
 * forwarding, conversations (direct, self-direct, group), notification preferences, user directory,
 * and API key self-service.
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MessagingAndChannelFlowIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:19-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static {
        POSTGRES.start();
    }

    @Override
    public Map<String, String> getProperties() {
        return Map.of(
                "datasources.default.url", POSTGRES.getJdbcUrl(),
                "datasources.default.username", POSTGRES.getUsername(),
                "datasources.default.password", POSTGRES.getPassword(),
                "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm",
                "micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret",
                "ichat.write-behind.enabled", "true",
                "ichat.write-behind.flush-interval-ms", "10"
        );
    }

    @Inject EmbeddedServer server;
    @Inject @Client("/") HttpClient client;
    @Inject UserRepository users;
    @Inject MessageRepository messageRepo;
    @Inject ApiKeyService apiKeys;
    @Inject ChannelService channelService;
    @Inject SidebarService sidebarService;
    @Inject DirectNoticeService directNotices;
    @Inject JsonMapper jsonMapper;

    @Test
    void fullChannelMessagingWebSocketConversationsAndPreferencesFlow() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        var alice = users.save(User.createNew(t, "sub-5b-alice", "alice5b", "alice5b@example.test", true, "Alice 5B", false));
        var bob = users.save(User.createNew(t, "sub-5b-bob", "bob5b", "bob5b@example.test", true, "Bob 5B", false));
        var carol = users.save(User.createNew(t, "sub-5b-carol", "carol5b", "carol5b@example.test", true, "Carol 5B", false));

        String aliceTok = apiKeys.create(alice, "alice-key", 7).rawToken();
        String bobTok = apiKeys.create(bob, "bob-key", 7).rawToken();
        String carolTok = apiKeys.create(carol, "carol-key", 7).rawToken();

        // Browser session for a workspace admin (so we can test workspace-admin-only channel destroy + API key CRUD)
        var jdkHttp = java.net.http.HttpClient.newHttpClient();
        var adminSessionResp = jdkHttp.send(
                java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                        + "/api/test-csrf/session-login?sub=sub-5b-wsadmin&username=wsadmin5b&admin=true"))
                        .GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(adminSessionResp.statusCode()).isEqualTo(200);
        String adminSession = extractCookie(adminSessionResp, "SESSION");
        String adminXsrf = extractCookieValue(adminSessionResp, "XSRF-TOKEN");
        String adminCookies = adminSession + "; XSRF-TOKEN=" + adminXsrf;

        // 1. Create PUBLIC channel + verify Long-as-String serialization on DTOs
        var pubRaw = client.toBlocking().exchange(
                HttpRequest.POST("/api/channels", Map.of(
                                "name", "Engineering Hub",
                                "description", "Main eng room",
                                "type", ChannelType.PUBLIC))
                        .bearerAuth(aliceTok), String.class);
        assertThat(pubRaw.code()).isEqualTo(200);
        var pub = jsonMapper.readValue(pubRaw.body(), ChannelDto.class);
        assertThat(pub.slug()).isEqualTo("engineering-hub");
        // Entity id MUST be serialized as JSON string (JS MAX_SAFE_INTEGER parity with Spring JacksonConfig)
        assertThat(pubRaw.body()).contains("\"id\":\"" + pub.id() + "\"");

        // Duplicate slug returns 409
        assertStatus(409, () -> client.toBlocking().exchange(
                HttpRequest.POST("/api/channels", Map.of("name", "Engineering Hub", "type", ChannelType.PUBLIC))
                        .bearerAuth(aliceTok), String.class));

        // 2. Non-member read vs write boundary on PUBLIC channel
        assertThat(client.toBlocking().exchange(
                HttpRequest.GET("/api/channels/" + pub.id() + "/messages").bearerAuth(bobTok), String.class).code())
                .isEqualTo(200);
        assertStatus(403, () -> client.toBlocking().exchange(
                HttpRequest.POST("/api/channels/" + pub.id() + "/messages", Map.of("body", "lurker post"))
                        .bearerAuth(bobTok), String.class));

        // Join PUBLIC channel -> now Bob can post
        assertThat(client.toBlocking().exchange(
                HttpRequest.POST("/api/channels/" + pub.id() + "/join", "").bearerAuth(bobTok), Void.class).code())
                .isEqualTo(204);

        // 3. HTTP post + verify boxed Long vs primitive long JSON contract
        var msgRaw = client.toBlocking().exchange(
                HttpRequest.POST("/api/channels/" + pub.id() + "/messages", Map.of("body", "Hello **world** @bob5b"))
                        .bearerAuth(aliceTok), String.class);
        assertThat(msgRaw.code()).isEqualTo(200);
        var msg1 = jsonMapper.readValue(msgRaw.body(), MessageDto.class);
        assertThat(msgRaw.body())
                .contains("\"id\":\"" + msg1.id() + "\"")
                .contains("\"channelId\":\"" + pub.id() + "\"")
                .contains("\"replyCount\":0")
                .contains("\"authorAvatarVersion\":0");
        assertThat(msg1.bodyHtml()).contains("<strong>world</strong>").contains("mention");

        // Bob has 1 unread mention in inbox; count serializes unread as JSON number
        var countRaw = client.toBlocking().exchange(
                HttpRequest.GET("/api/mentions/count").bearerAuth(bobTok), String.class);
        assertThat(countRaw.body()).contains("\"unread\":1");
        var inboxResp = client.toBlocking().exchange(
                HttpRequest.GET("/api/mentions").bearerAuth(bobTok), String.class);
        assertThat(inboxResp.body()).contains("Hello **world** @bob5b");
        assertThat(client.toBlocking().exchange(
                HttpRequest.POST("/api/mentions/read-all", "").bearerAuth(bobTok), String.class).body())
                .contains("\"channelsMarkedRead\":1");
        assertThat(client.toBlocking().exchange(
                HttpRequest.GET("/api/mentions/count").bearerAuth(bobTok), String.class).body())
                .contains("\"unread\":0");

        // 4. Real-time WebSocket write-behind send + typing + channel alerts
        var aliceFrames = new LinkedBlockingQueue<String>();
        var bobFrames = new LinkedBlockingQueue<String>();
        var aliceWs = openWs(aliceTok, aliceFrames);
        var bobWs = openWs(bobTok, bobFrames);
        try {
            sendWs(aliceWs, "{\"op\":\"sub\",\"id\":\"c1\",\"dest\":\"/topic/channels/" + pub.id() + "\",\"ack\":true}");
            sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"c1\",\"dest\":\"/topic/channels/" + pub.id() + "\",\"ack\":true}");
            sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"t1\",\"dest\":\"/topic/channels/" + pub.id() + "/typing\",\"ack\":true}");
            sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"a1\",\"dest\":\"/user/queue/channel-alerts\",\"ack\":true}");
            assertThat(awaitFrameContaining(aliceFrames, "\"op\":\"ack\"")).isNotNull();
            assertThat(awaitFrameContaining(bobFrames, "\"id\":\"a1\"")).isNotNull();

            // Send via WS without '@' -> goes through MessageWriteBehind batcher and broadcasts after commit
            sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/channels/" + pub.id()
                    + "/send\",\"body\":{\"body\":\"Batched hello from WS\",\"clientId\":\"cid-1\"}}");
            String wsEvent = awaitFrameContaining(bobFrames, "Batched hello from WS");
            assertThat(wsEvent).contains("\"clientId\":\"cid-1\"").contains("\"type\":\"created\"");
            String alertEvent = awaitFrameContaining(bobFrames, "/user/queue/channel-alerts");
            assertThat(alertEvent)
                    .startsWith("{\"op\":\"event\",\"dest\":\"/user/queue/channel-alerts\",\"body\":")
                    .contains("Batched hello from WS")
                    .contains("\"channelId\":\"" + pub.id() + "\"")
                    .contains("\"mentions\":[]")
                    .contains("\"threadParticipants\":[]")
                    .doesNotContain("\"parentId\"");
            // Confirm durability in Postgres
            assertThat(messageRepo.findRecentTopLevel(pub.id(), 10))
                    .anyMatch(m -> "Batched hello from WS".equals(m.bodyMarkdown()));

            // Typing event
            sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/channels/" + pub.id() + "/typing\"}");
            assertThat(awaitFrameContaining(bobFrames, "/topic/channels/" + pub.id() + "/typing"))
                    .contains("\"username\":\"alice5b\"");

            // 5. Private channel + kick revokes active WebSocket subscription immediately
            var priv = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/channels", Map.of("name", "Secret Lab", "type", ChannelType.PRIVATE))
                            .bearerAuth(aliceTok), ChannelDto.class);
            assertStatus(403, () -> client.toBlocking().exchange(
                    HttpRequest.GET("/api/channels/" + priv.id() + "/messages").bearerAuth(bobTok), String.class));
            client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + priv.id() + "/invite", Map.of("username", "bob5b"))
                            .bearerAuth(aliceTok), Void.class);
            sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"p1\",\"dest\":\"/topic/channels/" + priv.id() + "\",\"ack\":true}");
            assertThat(awaitFrameContaining(bobFrames, "\"id\":\"p1\"")).isNotNull();

            var privMsg = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/channels/" + priv.id() + "/messages", Map.of("body", "Confidential note"))
                            .bearerAuth(aliceTok), MessageDto.class);
            assertThat(awaitFrameContaining(bobFrames, "Confidential note")).isNotNull();

            // Bob saves the private message before being kicked
            client.toBlocking().exchange(
                    HttpRequest.PUT("/api/saved/messages/" + privMsg.id(), "").bearerAuth(bobTok), Void.class);
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.GET("/api/saved").bearerAuth(bobTok), String.class))
                    .contains("\"readable\":true").contains("Confidential note");

            // Alice kicks Bob -> live WS subscription is revoked AND saved message content is now withheld
            client.toBlocking().exchange(
                    HttpRequest.DELETE("/api/channels/" + priv.id() + "/members/bob5b").bearerAuth(aliceTok), Void.class);
            bobFrames.clear();
            client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + priv.id() + "/messages", Map.of("body", "Post-kick secret"))
                            .bearerAuth(aliceTok), MessageDto.class);
            assertThat(bobFrames.poll(350, TimeUnit.MILLISECONDS)).isNull();

            // Saved message is now unreadable (withheld), yet Bob can still unsave it
            var withheldSaved = client.toBlocking().retrieve(
                    HttpRequest.GET("/api/saved").bearerAuth(bobTok), String.class);
            assertThat(withheldSaved).contains("\"readable\":false").doesNotContain("Confidential note");
            client.toBlocking().exchange(
                    HttpRequest.DELETE("/api/saved/messages/" + privMsg.id()).bearerAuth(bobTok), Void.class);

            // 6. Forwarding from private channel requires acknowledgeDisclosure=true
            assertStatus(400, () -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/messages/" + privMsg.id() + "/forward",
                                    Map.of("channelId", pub.id(), "acknowledgeDisclosure", false))
                            .bearerAuth(aliceTok), String.class));
            var fwdResp = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/messages/" + privMsg.id() + "/forward",
                                    Map.of("channelId", pub.id(), "comment", "FYI", "acknowledgeDisclosure", true))
                            .bearerAuth(aliceTok), String.class);
            assertThat(fwdResp).contains("\"kind\":\"channel\"").contains("Confidential note");

            // 7. Reactions, pins, edit, thread replies, and delete
            var reacted = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/messages/" + msg1.id() + "/reactions", Map.of("emoji", "🚀"))
                            .bearerAuth(aliceTok), MessageDto.class);
            assertThat(reacted.reactions()).hasSize(1);
            assertThat(reacted.reactions().getFirst().mine()).isTrue();
            client.toBlocking().exchange(
                    HttpRequest.DELETE("/api/messages/" + msg1.id() + "/reactions/"
                            + URLEncoder.encode("🚀", StandardCharsets.UTF_8)).bearerAuth(aliceTok), Void.class);

            var pinned = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/messages/" + msg1.id() + "/pin", "").bearerAuth(bobTok), MessageDto.class);
            assertThat(pinned.pinnedAt()).isNotNull();
            var pinsList = client.toBlocking().retrieve(
                    HttpRequest.GET("/api/channels/" + pub.id() + "/pins").bearerAuth(carolTok),
                    Argument.listOf(MessageDto.class));
            assertThat(pinsList).hasSize(1);
            assertThat(pinsList.getFirst().pinnedByUsername()).isEqualTo("bob5b");

            // Author edit succeeds, non-author edit fails with 403
            assertStatus(403, () -> client.toBlocking().exchange(
                    HttpRequest.PATCH("/api/messages/" + msg1.id(), Map.of("body", "hijack")).bearerAuth(bobTok), String.class));
            var edited = client.toBlocking().retrieve(
                    HttpRequest.PATCH("/api/messages/" + msg1.id(), Map.of("body", "Edited body")).bearerAuth(aliceTok),
                    MessageDto.class);
            assertThat(edited.editedAt()).isNotNull();

            var reply = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/messages/" + msg1.id() + "/replies", Map.of("body", "Thread reply"))
                            .bearerAuth(bobTok), MessageDto.class);
            assertThat(reply.parentId()).isEqualTo(msg1.id());
            // Cannot pin a thread reply
            assertStatus(400, () -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/messages/" + reply.id() + "/pin", "").bearerAuth(bobTok), String.class));
            // Thread fetch returns parent + replies
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.GET("/api/messages/" + msg1.id() + "/thread").bearerAuth(aliceTok), String.class))
                    .contains("Thread reply");

            // 8. Archive freezes writes (except delete), unarchive restores writes
            client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + pub.id() + "/archive", "").bearerAuth(aliceTok), ChannelDto.class);
            assertStatus(403, () -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + pub.id() + "/messages", Map.of("body", "frozen"))
                            .bearerAuth(aliceTok), String.class));
            assertStatus(403, () -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + pub.id() + "/join", "").bearerAuth(carolTok), Void.class));
            // Deleting a message in an archived channel is still permitted
            client.toBlocking().exchange(
                    HttpRequest.DELETE("/api/messages/" + reply.id()).bearerAuth(bobTok), Void.class);
            client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + pub.id() + "/unarchive", "").bearerAuth(aliceTok), ChannelDto.class);

            // 9. Destroy requires workspace admin (channel admin Alice is refused with 403)
            assertStatus(403, () -> client.toBlocking().exchange(
                    HttpRequest.DELETE("/api/channels/" + priv.id() + "?name=Secret+Lab").bearerAuth(aliceTok), Void.class));
            // Workspace admin with wrong name gets 400
            var wrongNameDestroy = jdkHttp.send(
                    java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                            + "/api/channels/" + priv.id() + "?name=Wrong"))
                            .header("Cookie", adminCookies)
                            .header("X-XSRF-TOKEN", adminXsrf)
                            .DELETE().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            assertThat(wrongNameDestroy.statusCode()).isEqualTo(400);
            // Workspace admin with exact name succeeds (204)
            var okDestroy = jdkHttp.send(
                    java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                            + "/api/channels/" + priv.id() + "?name=Secret+Lab"))
                            .header("Cookie", adminCookies)
                            .header("X-XSRF-TOKEN", adminXsrf)
                            .DELETE().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            assertThat(okDestroy.statusCode()).isEqualTo(204);

            // 10. Conversations: direct, group, WS send, leave (400 on direct, 404 on non-member, 204 on group)
            var dm = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/conversations/direct", Map.of("username", "bob5b"))
                            .bearerAuth(aliceTok), ConversationDto.class);
            assertThat(dm.otherUsername()).isEqualTo("bob5b");
            // Non-member trying to leave DM gets 404 (no type oracle!)
            assertStatus(404, () -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/conversations/" + dm.id() + "/leave", "").bearerAuth(carolTok), Void.class));
            // Member trying to leave DIRECT gets 400
            assertStatus(400, () -> client.toBlocking().exchange(
                    HttpRequest.POST("/api/conversations/" + dm.id() + "/leave", "").bearerAuth(aliceTok), Void.class));

            var grp = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/conversations/group",
                                    Map.of("title", "Core Team", "members", List.of("bob5b", "carol5b")))
                            .bearerAuth(aliceTok), ConversationDto.class);
            var grpMsg = client.toBlocking().retrieve(
                    HttpRequest.POST("/api/conversations/" + grp.id() + "/messages", Map.of("body", "Hi team"))
                            .bearerAuth(aliceTok), ConversationMessageDto.class);
            assertThat(grpMsg.bodyMarkdown()).isEqualTo("Hi team");
            client.toBlocking().exchange(
                    HttpRequest.POST("/api/conversations/" + grp.id() + "/leave", "").bearerAuth(carolTok), Void.class);

            // Self-direct notice works and counts as unread in self-DM
            directNotices.deliver(alice, alice, "Reminder fired!");
            var aliceConvs = client.toBlocking().retrieve(
                    HttpRequest.GET("/api/conversations").bearerAuth(aliceTok), Argument.listOf(ConversationDto.class));
            assertThat(aliceConvs).anyMatch(c -> ConversationDto.SELF_TITLE.equals(c.title()));

            // 11. Notification preferences + sidebar + user directory + mention candidates
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.PUT("/api/channels/" + pub.id() + "/notify", Map.of("level", NotificationLevel.ALL))
                            .bearerAuth(bobTok), String.class)).contains("\"level\":\"ALL\"");
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.PUT("/api/channels/" + pub.id() + "/email-notify",
                                    Map.of("enabled", true, "delayMinutes", 10, "repeatMinutes", 60))
                            .bearerAuth(bobTok), String.class)).contains("\"effectiveDelayMinutes\":10");
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.PUT("/api/profile/notify-default", Map.of("level", NotificationLevel.MENTIONS))
                            .bearerAuth(bobTok), String.class)).contains("\"level\":\"MENTIONS\"");
            assertThat(sidebarService.joinedFor(bob).channels()).anyMatch(c -> c.id().equals(pub.id()));
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.GET("/api/users/directory?username=alice5b").bearerAuth(bobTok), String.class))
                    .contains("alice5b");
            assertThat(client.toBlocking().retrieve(
                    HttpRequest.GET("/api/mention-candidates?channelId=" + pub.id() + "&q=ch").bearerAuth(bobTok), String.class))
                    .contains("\"username\":\"channel\"");

            // 12. API key self-service forbids API keys (403), succeeds for browser session with Cache-Control: no-store
            assertStatus(403, () -> client.toBlocking().exchange(
                    HttpRequest.GET("/api/profile/api-keys").bearerAuth(aliceTok), String.class));
            var mintKeyResp = jdkHttp.send(
                    java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                            + "/api/profile/api-keys"))
                            .header("Cookie", adminCookies)
                            .header("X-XSRF-TOKEN", adminXsrf)
                            .header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"name\":\"cli\",\"expiryDays\":7}"))
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertThat(mintKeyResp.statusCode()).isEqualTo(201);
            assertThat(mintKeyResp.headers().firstValue(HttpHeaders.CACHE_CONTROL)).contains("no-store");
            assertThat(mintKeyResp.body()).contains("\"token\":\"ichat_");

            // 13. Last-admin departure hands over ADMIN to oldest remaining member (Bob)
            client.toBlocking().exchange(
                    HttpRequest.POST("/api/channels/" + pub.id() + "/leave", "").bearerAuth(aliceTok), Void.class);
            var reloadedPub = channelService.requireById(t, pub.id());
            assertThat(channelService.isAdmin(reloadedPub, bob)).isTrue();
            assertThat(channelService.members(reloadedPub)).singleElement()
                    .satisfies(m -> assertThat(m.role()).isEqualTo(ChannelRole.ADMIN));
        } finally {
            aliceWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            bobWs.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    private WebSocket openWs(String bearerToken, BlockingQueue<String> inbox) {
        var httpClient = java.net.http.HttpClient.newHttpClient();
        return httpClient.newWebSocketBuilder()
                .header("Authorization", "Bearer " + bearerToken)
                .buildAsync(URI.create("ws://127.0.0.1:" + server.getPort() + "/ws"), new WebSocket.Listener() {
                    private final StringBuilder buf = new StringBuilder();
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buf.append(data);
                        if (last) {
                            inbox.add(buf.toString());
                            buf.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }
                }).join();
    }

    private static void sendWs(WebSocket ws, String text) {
        ws.sendText(text, true).join();
    }

    private static String awaitFrameContaining(BlockingQueue<String> queue, String needle) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            String frame = queue.poll(200, TimeUnit.MILLISECONDS);
            if (frame != null && frame.contains(needle)) {
                return frame;
            }
        }
        return null;
    }

    private static void assertStatus(int expected, Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode())
                        .isEqualTo(expected));
    }

    private static String extractCookie(java.net.http.HttpResponse<?> resp, String name) {
        return resp.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith(name + "="))
                .map(c -> c.substring(0, c.indexOf(';')))
                .findFirst().orElseThrow();
    }

    private static String extractCookieValue(java.net.http.HttpResponse<?> resp, String name) {
        String kv = extractCookie(resp, name);
        return kv.substring(name.length() + 1);
    }
}
