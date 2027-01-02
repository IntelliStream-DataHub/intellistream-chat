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

package ai.intellistream.chat.multitenant;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.BrowserClient;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.MockKeycloakServer;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.OrgSpec;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.RecordingWs;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.TenantService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.ws.WsEndpoint;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.websocket.CloseReason;
import io.micronaut.websocket.WebSocketSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ACME_ORG_ID;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ACME_SLUG;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ALICE_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.BOB_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.CAROL_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.CLIENT_SECRET;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.GLOBEX_ORG_ID;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.GLOBEX_SLUG;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.OUTSIDER_SUB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * End-to-end multi-tenant WebSocket ({@code /ws}), Presence, Alerts, Typing, and 1:1 WebRTC Call
 * isolation tests against real PostgreSQL 18 and real Netty with colliding {@code @alice} handles
 * connected simultaneously to {@code acme} and {@code globex}.
 */
@Testcontainers
class MultiTenantWebSocketAndPresenceIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_mt_ws")
            .withUsername("ichat")
            .withPassword("ichat");

    @Test
    void isolatesPresenceSubscriptionsAlertsTypingWebRtcCallsAndTenantHandshakeAcrossTenants(@TempDir Path tempDir)
            throws Exception {
        try (MockKeycloakServer keycloak = new MockKeycloakServer();
             EmbeddedServer server = ApplicationContext.run(EmbeddedServer.class, Map.ofEntries(
                     Map.entry("micronaut.server.port", -1),
                     Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                     Map.entry("datasources.default.username", POSTGRES.getUsername()),
                     Map.entry("datasources.default.password", POSTGRES.getPassword()),
                     Map.entry("ichat.security.keycloak.issuer-uri", keycloak.issuerUri()),
                     Map.entry("micronaut.security.oauth2.enabled", true),
                     Map.entry("micronaut.security.oauth2.clients.keycloak.client-secret", CLIENT_SECRET),
                     Map.entry("ichat.test.mt-probe", "true"),
                     Map.entry("ichat.calls.enabled", true),
                     Map.entry("ichat.calls.turn-urls", "turn:turn.example.test:3478?transport=udp"),
                     Map.entry("ichat.calls.turn-secret", "mt-ws-turn-secret"),
                     Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                     Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                     Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                     Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                     Map.entry("ichat.link-previews.enabled", false),
                     Map.entry("ichat.cleanup.enabled", false),
                     Map.entry("ichat.moderation.purge-enabled", false),
                     Map.entry("ichat.mail.scheduler-enabled", false),
                     Map.entry("ichat.write-behind.enabled", false)))) {

            var ctx = server.getApplicationContext();
            var tenantService = ctx.getBean(TenantService.class);
            var userService = ctx.getBean(UserService.class);
            var channelService = ctx.getBean(ChannelService.class);
            var conversationService = ctx.getBean(ConversationService.class);
            var apiKeyService = ctx.getBean(ApiKeyService.class);
            var wsEndpoint = ctx.getBean(WsEndpoint.class);
            var wsHub = ctx.getBean(WsHub.class);
            var jsonMapper = ctx.getBean(JsonMapper.class);

            Tenant acme = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(ACME_ORG_ID, ACME_SLUG, List.of("/workspace-admins")));
            Tenant globex = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(GLOBEX_ORG_ID, GLOBEX_SLUG, List.of("/workspace-admins")));

            // Colliding @alice handles in acme & globex (same Keycloak sub)
            User aliceAcme = userService.upsert(acme.id(), new UserService.ClaimView(
                    ALICE_SUB, "alice", "alice@example.test", true, "Alice Acme", true));
            User aliceGlobex = userService.upsert(globex.id(), new UserService.ClaimView(
                    ALICE_SUB, "alice", "alice@example.test", true, "Alice Globex", false));
            User bobAcme = userService.upsert(acme.id(), new UserService.ClaimView(
                    BOB_SUB, "bob", "bob@acme.example", true, "Bob Acme", false));
            User carolGlobex = userService.upsert(globex.id(), new UserService.ClaimView(
                    CAROL_SUB, "carol", "carol@globex.example", true, "Carol Globex", true));

            Channel acmePublic = channelService.create("acme-pub-ws", "Acme public", ChannelType.PUBLIC, aliceAcme, true);
            channelService.join(acmePublic, bobAcme);
            Conversation acmeDm = conversationService.directBetween(aliceAcme, bobAcme);
            Conversation globexDm = conversationService.directBetween(aliceGlobex, carolGlobex);

            String aliceJwt = keycloak.signJwt(ALICE_SUB, "alice", "alice@example.test",
                    "Alice", List.of(OrgSpec.acmeAdmin(), OrgSpec.globexMember()));
            String outsiderJwt = keycloak.signJwt(OUTSIDER_SUB, "outsider", "outsider@example.test",
                    "Outsider", List.of());
            String aliceAcmeKey = apiKeyService.create(aliceAcme, "ws-alice-acme", 7).rawToken();
            String bobAcmeKey = apiKeyService.create(bobAcme, "ws-bob-acme", 7).rawToken();
            String carolGlobexKey = apiKeyService.create(carolGlobex, "ws-carol-globex", 7).rawToken();

            int port = server.getPort();
            var httpClient = HttpClient.newHttpClient();

            // -----------------------------------------------------------------
            // 1. Missing / mismatched ?tenant= rejected at handshake AND 1008 in WsEndpoint
            // -----------------------------------------------------------------
            // 2-org Bearer JWT without ?tenant= -> 400
            assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceJwt)
                    .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), new RecordingWs())
                    .get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("Unexpected HTTP response status code 400");

            // 0-org Bearer JWT -> 403
            assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + outsiderJwt)
                    .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), new RecordingWs())
                    .get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("Unexpected HTTP response status code 403");

            // acme-pinned API key with mismatched ?tenant=globex -> 403
            assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceAcmeKey)
                    .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws?tenant=" + GLOBEX_SLUG), new RecordingWs())
                    .get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("Unexpected HTTP response status code 403");

            // Browser session active in globex connecting with stale ?tenant=acme -> 409
            var aliceBrowser = new BrowserClient(port);
            assertThat(aliceBrowser.loginSession(ALICE_SUB, "alice", "Alice",
                    List.of(OrgSpec.acmeAdmin(), OrgSpec.globexMember())).statusCode()).isEqualTo(200);
            assertThat(aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", GLOBEX_SLUG), Map.of()).statusCode())
                    .isEqualTo(303);
            assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                    .header(HttpHeaders.COOKIE, aliceBrowser.cookieHeader())
                    .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws?tenant=" + ACME_SLUG), new RecordingWs())
                    .get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("Unexpected HTTP response status code 409");

            // Defense-in-depth WsEndpoint.onOpen closes with 1008 on missing TenantContext or mismatched ?tenant=
            WebSocketSession mockNoTenantSession = mock(WebSocketSession.class);
            wsEndpoint.onOpen(mockNoTenantSession, HttpRequest.GET("/ws"));
            var closeCaptor = ArgumentCaptor.forClass(CloseReason.class);
            verify(mockNoTenantSession).close(closeCaptor.capture());
            assertThat(closeCaptor.getValue().getCode()).isEqualTo(1008);
            assertThat(closeCaptor.getValue().getReason()).isEqualTo("tenant_required");

            WebSocketSession mockMismatchSession = mock(WebSocketSession.class);
            var mismatchReq = HttpRequest.GET("/ws?tenant=" + GLOBEX_SLUG);
            mismatchReq.setAttribute(TenantContext.REQUEST_ATTR,
                    new TenantContext(acme.id(), ACME_SLUG, ACME_ORG_ID, acme.name(), true, List.of()));
            wsEndpoint.onOpen(mockMismatchSession, mismatchReq);
            var mismatchCaptor = ArgumentCaptor.forClass(CloseReason.class);
            verify(mockMismatchSession).close(mismatchCaptor.capture());
            assertThat(mismatchCaptor.getValue().getCode()).isEqualTo(1008);
            assertThat(mismatchCaptor.getValue().getReason()).isEqualTo("tenant_switched");

            // -----------------------------------------------------------------
            // 2. Connect colliding @alice simultaneously to acme & globex over live /ws
            // -----------------------------------------------------------------
            var aliceAcmeRec = new RecordingWs();
            var aliceGlobexRec = new RecordingWs();
            var carolGlobexRec = new RecordingWs();

            WebSocket aliceAcmeWs = openWs(httpClient, port, "/ws?tenant=" + ACME_SLUG, aliceJwt, aliceAcmeRec);
            WebSocket aliceGlobexWs = openWs(httpClient, port, "/ws?tenant=" + GLOBEX_SLUG, aliceJwt, aliceGlobexRec);
            WebSocket carolGlobexWs = openWs(httpClient, port, "/ws?tenant=" + GLOBEX_SLUG, carolGlobexKey, carolGlobexRec);

            try {
                // Subscribe all three to /topic/presence + user alert/call queues
                subAndAck(aliceAcmeWs, aliceAcmeRec, "p-aa", "/topic/presence");
                subAndAck(aliceAcmeWs, aliceAcmeRec, "ca-aa", "/user/queue/channel-alerts");
                subAndAck(aliceAcmeWs, aliceAcmeRec, "da-aa", "/user/queue/conversation-alerts");
                subAndAck(aliceAcmeWs, aliceAcmeRec, "call-aa", "/user/queue/calls");
                subAndAck(aliceAcmeWs, aliceAcmeRec, "ch-aa", "/topic/channels/" + acmePublic.id());
                subAndAck(aliceAcmeWs, aliceAcmeRec, "cht-aa", "/topic/channels/" + acmePublic.id() + "/typing");
                subAndAck(aliceAcmeWs, aliceAcmeRec, "dm-aa", "/topic/conversations/" + acmeDm.id());
                subAndAck(aliceAcmeWs, aliceAcmeRec, "dmt-aa", "/topic/conversations/" + acmeDm.id() + "/typing");

                subAndAck(aliceGlobexWs, aliceGlobexRec, "p-ag", "/topic/presence");
                subAndAck(aliceGlobexWs, aliceGlobexRec, "ca-ag", "/user/queue/channel-alerts");
                subAndAck(aliceGlobexWs, aliceGlobexRec, "da-ag", "/user/queue/conversation-alerts");
                subAndAck(aliceGlobexWs, aliceGlobexRec, "call-ag", "/user/queue/calls");

                subAndAck(carolGlobexWs, carolGlobexRec, "p-cg", "/topic/presence");
                subAndAck(carolGlobexWs, carolGlobexRec, "call-cg", "/user/queue/calls");

                // Drain any initial connect presence bursts from our own setup
                aliceAcmeRec.drainMillis(650);
                aliceGlobexRec.drainMillis(650);
                carolGlobexRec.drainMillis(650);

                // -----------------------------------------------------------------
                // 3. Cross-tenant SUBSCRIBE to acme's PUBLIC channel from globex is rejected!
                // -----------------------------------------------------------------
                sendWs(aliceGlobexWs, "{\"op\":\"sub\",\"id\":\"x-pub-ag\",\"dest\":\"/topic/channels/"
                        + acmePublic.id() + "\",\"ack\":true}");
                String agErr = aliceGlobexRec.awaitContaining("\"op\":\"err\"");
                assertThat(agErr).contains("\"code\":\"not_found\"");

                sendWs(carolGlobexWs, "{\"op\":\"sub\",\"id\":\"x-pub-cg\",\"dest\":\"/topic/channels/"
                        + acmePublic.id() + "\",\"ack\":true}");
                String cgErr = carolGlobexRec.awaitContaining("\"op\":\"err\"");
                assertThat(cgErr).contains("\"code\":\"not_found\"");

                // -----------------------------------------------------------------
                // 4. Presence ONLINE / OFFLINE transitions in acme NEVER leak to globex
                // -----------------------------------------------------------------
                var bobAcmeRec = new RecordingWs();
                WebSocket bobAcmeWs = openWs(httpClient, port, "/ws?tenant=" + ACME_SLUG, bobAcmeKey, bobAcmeRec);
                try {
                    subAndAck(bobAcmeWs, bobAcmeRec, "p-ba", "/topic/presence");
                    subAndAck(bobAcmeWs, bobAcmeRec, "call-ba", "/user/queue/calls");

                    // aliceAcme receives bob ONLINE on /topic/presence
                    String bobOnline = aliceAcmeRec.awaitContaining("\"username\":\"bob\"");
                    assertThat(bobOnline).contains("\"/topic/presence\"").contains("\"online\":true");
                    // globex subscribers NEVER see bob ONLINE
                    aliceGlobexRec.assertNoFrameContaining(700, "\"username\":\"bob\"");
                    carolGlobexRec.assertNoFrameContaining(200, "\"username\":\"bob\"");

                    // -----------------------------------------------------------------
                    // 5. Channel & DM messages, alerts, and typing in acme NEVER reach @alice in globex
                    // -----------------------------------------------------------------
                    sendWs(bobAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/channels/" + acmePublic.id()
                            + "/send\",\"body\":{\"body\":\"Hey @alice acme-only-msg-101\"}}");
                    assertThat(aliceAcmeRec.awaitContaining("acme-only-msg-101"))
                            .contains("/topic/channels/" + acmePublic.id());
                    assertThat(aliceAcmeRec.awaitContaining("/user/queue/channel-alerts"))
                            .contains("acme-only-msg-101");

                    sendWs(bobAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/channels/" + acmePublic.id()
                            + "/typing\",\"body\":{}}");
                    assertThat(aliceAcmeRec.awaitContaining("/topic/channels/" + acmePublic.id() + "/typing"))
                            .contains("\"username\":\"bob\"");

                    sendWs(bobAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/conversations/" + acmeDm.id()
                            + "/send\",\"body\":{\"body\":\"Acme private DM 202\"}}");
                    assertThat(aliceAcmeRec.awaitContaining("Acme private DM 202"))
                            .contains("/topic/conversations/" + acmeDm.id());
                    assertThat(aliceAcmeRec.awaitContaining("/user/queue/conversation-alerts"))
                            .contains("Acme private DM 202");

                    sendWs(bobAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/conversations/" + acmeDm.id()
                            + "/typing\",\"body\":{}}");
                    assertThat(aliceAcmeRec.awaitContaining("/topic/conversations/" + acmeDm.id() + "/typing"))
                            .contains("\"username\":\"bob\"");

                    // Single-pass non-destructive check: colliding @alice in globex received ZERO
                    // acme channel messages, DM messages, alerts, or typing frames!
                    aliceGlobexRec.assertNoFrameContaining(400,
                            "acme-only-msg-101",
                            "Acme private DM 202",
                            "/typing",
                            "/user/queue/channel-alerts",
                            "/user/queue/conversation-alerts");

                    // -----------------------------------------------------------------
                    // 6. 1:1 WebRTC call for @alice in acme does NOT mark @alice busy in globex,
                    //    and call invites/signals stay strictly isolated!
                    // -----------------------------------------------------------------
                    // Bob calls @alice in acme and @alice accepts -> @alice is ACTIVE in a call in acme
                    sendWs(bobAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/calls/invite\",\"body\":{\"conversationId\":\""
                            + acmeDm.id() + "\",\"media\":\"AUDIO\"}}");
                    assertThat(bobAcmeRec.awaitContaining("\"type\":\"ringing\"")).isNotNull();
                    String acmeInvite = aliceAcmeRec.awaitContaining("\"type\":\"invite\"");
                    String acmeCallId = jsonMapper.readValue(acmeInvite, JsonNode.class)
                            .get("body").get("callId").getStringValue();
                    sendWs(aliceAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + acmeCallId
                            + "/accept\",\"body\":{}}");
                    assertThat(bobAcmeRec.awaitContaining("\"type\":\"accepted\"")).contains(acmeCallId);
                    assertThat(aliceAcmeRec.awaitContaining("\"type\":\"accepted\"")).contains(acmeCallId);

                    // @alice in globex received ZERO call frames from acme
                    aliceGlobexRec.assertNoFrameContaining(300, acmeCallId, "\"type\":\"invite\"");

                    // While @alice is engaged in acme's active call, Carol invites @alice in globex -> SUCCEEDS!
                    sendWs(carolGlobexWs, "{\"op\":\"send\",\"dest\":\"/app/calls/invite\",\"body\":{\"conversationId\":\""
                            + globexDm.id() + "\",\"media\":\"VIDEO\"}}");
                    assertThat(carolGlobexRec.awaitContaining("\"type\":\"ringing\"")).isNotNull();
                    String globexInvite = aliceGlobexRec.awaitContaining("\"type\":\"invite\"");
                    assertThat(globexInvite).contains("\"peer\":\"carol\"");
                    String globexCallId = jsonMapper.readValue(globexInvite, JsonNode.class)
                            .get("body").get("callId").getStringValue();
                    assertThat(globexCallId).isNotEqualTo(acmeCallId);

                    sendWs(aliceGlobexWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + globexCallId
                            + "/accept\",\"body\":{}}");
                    assertThat(carolGlobexRec.awaitContaining("\"type\":\"accepted\"")).contains(globexCallId);
                    assertThat(aliceGlobexRec.awaitContaining("\"type\":\"accepted\"")).contains(globexCallId);

                    // SDP offer in acme reaches ONLY bobAcme (NEVER aliceGlobex or carolGlobex)
                    sendWs(aliceAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + acmeCallId
                            + "/signal\",\"body\":{\"kind\":\"offer\",\"payload\":{\"sdp\":\"v=0-acme-sdp\"}}}");
                    assertThat(bobAcmeRec.awaitContaining("v=0-acme-sdp")).contains("\"signalKind\":\"offer\"");
                    aliceGlobexRec.assertNoFrameContaining(250, "v=0-acme-sdp");
                    carolGlobexRec.assertNoFrameContaining(100, "v=0-acme-sdp");

                    // SDP offer in globex reaches ONLY carolGlobex (NEVER aliceAcme or bobAcme)
                    sendWs(aliceGlobexWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + globexCallId
                            + "/signal\",\"body\":{\"kind\":\"offer\",\"payload\":{\"sdp\":\"v=0-globex-sdp\"}}}");
                    assertThat(carolGlobexRec.awaitContaining("v=0-globex-sdp")).contains("\"signalKind\":\"offer\"");
                    aliceAcmeRec.assertNoFrameContaining(250, "v=0-globex-sdp");
                    bobAcmeRec.assertNoFrameContaining(100, "v=0-globex-sdp");

                    // Cross-tenant call invite (carolGlobex targeting acmeDm) -> rejected (not_found)
                    sendWs(carolGlobexWs, "{\"op\":\"send\",\"dest\":\"/app/calls/invite\",\"body\":{\"conversationId\":\""
                            + acmeDm.id() + "\",\"media\":\"AUDIO\"}}");
                    assertThat(carolGlobexRec.awaitContaining("\"op\":\"err\"")).contains("\"code\":\"not_found\"");

                    // Hang up both calls cleanly
                    sendWs(bobAcmeWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + acmeCallId + "/hangup\",\"body\":{}}");
                    assertThat(aliceAcmeRec.awaitContaining("\"type\":\"ended\"")).contains(acmeCallId);
                    sendWs(carolGlobexWs, "{\"op\":\"send\",\"dest\":\"/app/calls/" + globexCallId + "/hangup\",\"body\":{}}");
                    assertThat(aliceGlobexRec.awaitContaining("\"type\":\"ended\"")).contains(globexCallId);

                    // Disconnecting aliceAcme via hub (1008) closes ONLY aliceAcme while aliceGlobex stays alive!
                    // Positive control: bobAcme (subscribed to /topic/presence in acme) observes alice OFFLINE,
                    // while carolGlobex NEVER sees @alice go OFFLINE in globex!
                    wsHub.disconnectUser(aliceAcme.id());
                    assertThat(aliceAcmeRec.awaitCloseCode(5)).isEqualTo(1008);
                    String aliceOfflineInAcme = bobAcmeRec.awaitContaining("\"username\":\"alice\"");
                    assertThat(aliceOfflineInAcme).contains("\"/topic/presence\"").contains("\"online\":false");
                    carolGlobexRec.assertNoFrameContaining(700, "\"online\":false");
                    // aliceGlobex is still connected and responsive
                    sendWs(aliceGlobexWs, "{\"op\":\"ping\"}");
                    assertThat(aliceGlobexRec.awaitContaining("\"op\":\"pong\"")).isNotNull();

                    // Reconnect aliceAcme as positive control for bob's OFFLINE transition in acme
                    var aliceAcmeRec2 = new RecordingWs();
                    WebSocket aliceAcmeWs2 = openWs(httpClient, port, "/ws?tenant=" + ACME_SLUG, aliceJwt, aliceAcmeRec2);
                    try {
                        subAndAck(aliceAcmeWs2, aliceAcmeRec2, "p-aa2", "/topic/presence");
                        aliceAcmeRec2.drainMillis(650);

                        bobAcmeWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();

                        // Positive control: acme subscriber observes bob OFFLINE, globex NEVER does
                        String bobOfflineInAcme = aliceAcmeRec2.awaitContaining("\"username\":\"bob\"");
                        assertThat(bobOfflineInAcme).contains("\"/topic/presence\"").contains("\"online\":false");
                        aliceGlobexRec.assertNoFrameContaining(700, "\"username\":\"bob\"");
                        carolGlobexRec.assertNoFrameContaining(200, "\"username\":\"bob\"");
                    } finally {
                        try { aliceAcmeWs2.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
                    }
                } finally {
                    try { bobAcmeWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
                }
            } finally {
                try { aliceAcmeWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
                try { aliceGlobexWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
                try { carolGlobexWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
            }
        }
    }

    private static WebSocket openWs(HttpClient httpClient,
                                    int port,
                                    String pathAndQuery,
                                    String bearerToken,
                                    RecordingWs listener) throws Exception {
        return httpClient.newWebSocketBuilder()
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken)
                .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                .buildAsync(URI.create("ws://127.0.0.1:" + port + pathAndQuery), listener)
                .get(5, TimeUnit.SECONDS);
    }

    private static void subAndAck(WebSocket ws, RecordingWs rec, String id, String dest) throws InterruptedException {
        sendWs(ws, "{\"op\":\"sub\",\"id\":\"" + id + "\",\"dest\":\"" + dest + "\",\"ack\":true}");
        assertThat(rec.awaitContaining("\"id\":\"" + id + "\"")).contains("\"op\":\"ack\"");
    }

    private static void sendWs(WebSocket ws, String json) {
        ws.sendText(json, true).join();
    }
}
