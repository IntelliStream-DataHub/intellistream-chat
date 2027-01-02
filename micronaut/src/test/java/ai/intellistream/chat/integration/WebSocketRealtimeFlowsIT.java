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

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.runtime.server.EmbeddedServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end live WebSocket {@code /ws} integration tests against real PostgreSQL 18 + Netty:
 * 1:1 WebRTC call signalling ({@code invite} → {@code accept} → {@code offer}/{@code answer}/
 * {@code candidate} → {@code hangup} + {@code /api/calls/ice}), DM/group live messaging + typing +
 * member-leave subscription revocation, and live {@code /topic/presence} online/offline lifecycle.
 */
@Testcontainers
class WebSocketRealtimeFlowsIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine")
            .withDatabaseName("ichat_ws_flows")
            .withUsername("ichat")
            .withPassword("ichat");

    @Test
    void webrtcCallSignallingGroupDmRevocationAndPresenceWorkOverLiveWebSocket(@TempDir Path tempDir)
            throws Exception {
        try (EmbeddedServer server = ApplicationContext.run(EmbeddedServer.class, Map.ofEntries(
                Map.entry("micronaut.server.port", -1),
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.enabled", false),
                Map.entry("ichat.calls.enabled", true),
                Map.entry("ichat.calls.turn-urls", "turn:turn.example.test:3478?transport=udp"),
                Map.entry("ichat.calls.turn-secret", "super-secret-coturn-key"),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                Map.entry("ichat.link-previews.enabled", false),
                Map.entry("ichat.cleanup.enabled", false),
                Map.entry("ichat.moderation.purge-enabled", false),
                Map.entry("ichat.mail.scheduler-enabled", false),
                Map.entry("ichat.write-behind.enabled", false)));
             HttpClient http = HttpClient.create(server.getURL())) {

            var ctx = server.getApplicationContext();
            var userService = ctx.getBean(UserService.class);
            var apiKeys = ctx.getBean(ApiKeyService.class);
            var conversations = ctx.getBean(ConversationService.class);
            var jsonMapper = ctx.getBean(JsonMapper.class);

            long t = Tenant.DEFAULT_TENANT_ID;
            User alice = userService.upsert(t, new UserService.ClaimView(
                    "ws-sub-alice", "alicews", "alicews@example.test", true, "Alice WS", false));
            User bob = userService.upsert(t, new UserService.ClaimView(
                    "ws-sub-bob", "bobws", "bobws@example.test", true, "Bob WS", false));
            User carol = userService.upsert(t, new UserService.ClaimView(
                    "ws-sub-carol", "carolws", "carolws@example.test", true, "Carol WS", false));

            String aliceTok = apiKeys.create(alice, "ws-alice", 7).rawToken();
            String bobTok = apiKeys.create(bob, "ws-bob", 7).rawToken();

            var dm = conversations.directBetween(alice, bob);
            var group = conversations.createGroup("WS Group", alice, List.of(bob, carol));

            // 1. Verify /api/calls/ice returns HMAC-signed TURN credentials
            String iceJson = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/calls/ice").bearerAuth(aliceTok), String.class);
            assertThat(iceJson)
                    .contains("\"available\":true")
                    .contains("turn:turn.example.test:3478?transport=udp")
                    .contains("\"username\":")
                    .contains("\"credential\":");

            BlockingQueue<String> aliceFrames = new LinkedBlockingQueue<>();
            BlockingQueue<String> bobFrames = new LinkedBlockingQueue<>();
            WebSocket aliceWs = openWs(server, aliceTok, aliceFrames);
            try {
                // Subscribe Alice to /topic/presence before Bob connects so we observe Bob coming ONLINE
                sendWs(aliceWs, "{\"op\":\"sub\",\"id\":\"p1\",\"dest\":\"/topic/presence\",\"ack\":true}");
                assertThat(awaitFrameContaining(aliceFrames, "\"id\":\"p1\"")).isNotNull();

                WebSocket bobWs = openWs(server, bobTok, bobFrames);
                try {
                    // 2. Presence broadcast: Bob coming online reaches Alice on /topic/presence
                    String bobOnline = awaitFrameContaining(aliceFrames, "\"username\":\"bobws\"");
                    assertThat(bobOnline).contains("\"online\":true");

                    // 3. 1:1 WebRTC call signalling end-to-end over /ws
                    sendWs(aliceWs, "{\"op\":\"sub\",\"id\":\"call-a\",\"dest\":\"/user/queue/calls\",\"ack\":true}");
                    sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"call-b\",\"dest\":\"/user/queue/calls\",\"ack\":true}");
                    assertThat(awaitFrameContaining(aliceFrames, "\"id\":\"call-a\"")).isNotNull();
                    assertThat(awaitFrameContaining(bobFrames, "\"id\":\"call-b\"")).isNotNull();

                    sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/calls/invite\",\"body\":{\"conversationId\":\""
                            + dm.id() + "\",\"media\":\"VIDEO\"}}");
                    String ringingFrame = awaitFrameContaining(aliceFrames, "\"type\":\"ringing\"");
                    String incomingFrame = awaitFrameContaining(bobFrames, "\"type\":\"invite\"");
                    assertThat(ringingFrame).contains("\"media\":\"VIDEO\"");
                    assertThat(incomingFrame).contains("\"peer\":\"alicews\"");

                    JsonNode incomingNode = jsonMapper.readValue(incomingFrame, JsonNode.class);
                    String callId = incomingNode.get("body").get("callId").getStringValue();
                    assertThat(callId).isNotBlank();

                    // Bob accepts -> both receive accepted
                    sendWs(bobWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + callId + "/accept\",\"body\":{}}");
                    assertThat(awaitFrameContaining(aliceFrames, "\"type\":\"accepted\"")).contains(callId);
                    assertThat(awaitFrameContaining(bobFrames, "\"type\":\"accepted\"")).contains(callId);

                    // SDP offer (Alice -> Bob) & answer + ICE candidate (Bob -> Alice)
                    sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + callId
                            + "/signal\",\"body\":{\"kind\":\"offer\",\"payload\":{\"sdp\":\"v=0-offer\"}}}");
                    assertThat(awaitFrameContaining(bobFrames, "v=0-offer")).contains("\"signalKind\":\"offer\"");

                    sendWs(bobWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + callId
                            + "/signal\",\"body\":{\"kind\":\"answer\",\"payload\":{\"sdp\":\"v=0-answer\"}}}");
                    assertThat(awaitFrameContaining(aliceFrames, "v=0-answer")).contains("\"signalKind\":\"answer\"");

                    sendWs(bobWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + callId
                            + "/signal\",\"body\":{\"kind\":\"candidate\",\"payload\":{\"candidate\":\"cand-1\"}}}");
                    assertThat(awaitFrameContaining(aliceFrames, "cand-1")).contains("\"signalKind\":\"candidate\"");

                    // Hangup -> both receive ended
                    sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + callId + "/hangup\",\"body\":{}}");
                    assertThat(awaitFrameContaining(aliceFrames, "\"type\":\"ended\"")).contains("HANGUP");
                    assertThat(awaitFrameContaining(bobFrames, "\"type\":\"ended\"")).contains("HANGUP");

                    // 4. Group conversation live WS messaging + typing + member-leave revocation
                    sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"g1\",\"dest\":\"/topic/conversations/" + group.id() + "\",\"ack\":true}");
                    sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"gt1\",\"dest\":\"/topic/conversations/" + group.id() + "/typing\",\"ack\":true}");
                    sendWs(bobWs, "{\"op\":\"sub\",\"id\":\"ga1\",\"dest\":\"/user/queue/conversation-alerts\",\"ack\":true}");
                    assertThat(awaitFrameContaining(bobFrames, "\"id\":\"ga1\"")).isNotNull();

                    sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/conversations/" + group.id()
                            + "/send\",\"body\":{\"body\":\"Hello group over WS!\"}}");
                    assertThat(awaitFrameContaining(bobFrames, "Hello group over WS!"))
                            .contains("/topic/conversations/" + group.id());
                    assertThat(awaitFrameContaining(bobFrames, "/user/queue/conversation-alerts"))
                            .contains("Hello group over WS!");

                    sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/conversations/" + group.id()
                            + "/typing\",\"body\":{}}");
                    assertThat(awaitFrameContaining(bobFrames, "/topic/conversations/" + group.id() + "/typing"))
                            .contains("\"username\":\"alicews\"");

                    // Bob leaves group -> active WS subscription is revoked immediately.
                    // Subscribe Alice to the same group topic as a positive control so we prove
                    // the post-leave message actually succeeded and was broadcast to remaining members.
                    sendWs(aliceWs, "{\"op\":\"sub\",\"id\":\"ag1\",\"dest\":\"/topic/conversations/" + group.id() + "\",\"ack\":true}");
                    assertThat(awaitFrameContaining(aliceFrames, "\"id\":\"ag1\"")).isNotNull();

                    http.toBlocking().exchange(
                            HttpRequest.POST("/api/conversations/" + group.id() + "/leave", "").bearerAuth(bobTok));
                    bobFrames.clear();
                    aliceFrames.clear();
                    sendWs(aliceWs, "{\"op\":\"send\",\"dest\":\"/app/conversations/" + group.id()
                            + "/send\",\"body\":{\"body\":\"After Bob left secret\"}}");
                    assertThat(awaitFrameContaining(aliceFrames, "After Bob left secret"))
                            .contains("/topic/conversations/" + group.id());
                    assertThat(awaitFrameContainingOrNull(bobFrames, "After Bob left secret", 500)).isNull();
                } finally {
                    bobWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
                }

                // 5. Presence broadcast: Bob disconnecting triggers OFFLINE on /topic/presence
                String bobOffline = awaitFrameContaining(aliceFrames, "\"online\":false");
                assertThat(bobOffline).contains("\"username\":\"bobws\"");
            } finally {
                aliceWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
            }
        }
    }

    private static WebSocket openWs(EmbeddedServer server, String bearerToken, BlockingQueue<String> sink) {
        var http = java.net.http.HttpClient.newHttpClient();
        URI uri = URI.create("ws://127.0.0.1:" + server.getPort() + "/ws");
        return http.newWebSocketBuilder()
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken)
                .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + server.getPort())
                .buildAsync(uri, new WebSocket.Listener() {
                    private final StringBuilder buf = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buf.append(data);
                        if (last) {
                            sink.offer(buf.toString());
                            buf.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }
                }).join();
    }

    private static void sendWs(WebSocket ws, String json) {
        ws.sendText(json, true).join();
    }

    private static String awaitFrameContaining(BlockingQueue<String> queue, String needle) throws InterruptedException {
        String found = awaitFrameContainingOrNull(queue, needle, 5000);
        assertThat(found).as("Timed out waiting for WS frame containing: %s", needle).isNotNull();
        return found;
    }

    private static String awaitFrameContainingOrNull(BlockingQueue<String> queue, String needle, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            String frame = queue.poll(remMs, TimeUnit.MILLISECONDS);
            if (frame != null && frame.contains(needle)) {
                return frame;
            }
        }
        return null;
    }
}
