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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end Netty WebSocket integration tests against real PostgreSQL 18 using JDK's native
 * {@link java.net.http.WebSocket} client.
 */
@MicronautTest(transactional = false, environments = "bench")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebSocketAccessIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:18-alpine")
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
                "micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret"
        );
    }

    @Inject EmbeddedServer server;
    @Inject UserRepository users;
    @Inject ChannelRepository channels;
    @Inject ChannelMemberRepository channelMembers;
    @Inject ConversationRepository conversations;
    @Inject ConversationMemberRepository conversationMembers;
    @Inject ApiKeyService apiKeys;
    @Inject WsHub hub;

    @Test
    void enforcesAuthRoomMembershipZeroCopyFanOutRevocationAndSuspensionOverRealNettyWs() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        var alice = users.save(User.createNew(t, "sub-ws-alice", "wsalice", "wsalice@example.test", true, "WS Alice", false));
        var bob = users.save(User.createNew(t, "sub-ws-bob", "wsbob", "wsbob@example.test", true, "WS Bob", false));
        var aliceKey = apiKeys.create(alice, "ws-alice", 7).rawToken();
        var bobKey = apiKeys.create(bob, "ws-bob", 7).rawToken();

        var publicCh = channels.save(Channel.createNew(t, "ws-public", "ws-public", null, ChannelType.PUBLIC, alice.id()));
        var privateCh = channels.save(Channel.createNew(t, "ws-private", "ws-private", null, ChannelType.PRIVATE, alice.id()));
        channelMembers.save(ChannelMember.createNew(t, privateCh.id(), alice.id(), ChannelRole.ADMIN));

        var dm = conversations.save(new Conversation(null, t, ConversationType.DIRECT, "dm:" + alice.id() + ":" + bob.id(),
                null, alice.id(), Instant.now()));
        conversationMembers.save(ConversationMember.createNew(t, dm.id(), alice.id()));

        URI wsUri = URI.create("ws://127.0.0.1:" + server.getPort() + "/ws");
        var httpClient = HttpClient.newHttpClient();

        // 1. Unauthenticated upgrade is refused
        assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                .buildAsync(wsUri, new RecordingListener())
                .get(5, TimeUnit.SECONDS))
                .isInstanceOf(Exception.class);

        // 1b. Cross-origin browser upgrade (CSWSH) is refused at the HTTP upgrade handshake (403)
        assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                .header("Authorization", "Bearer " + aliceKey)
                .header("Origin", "https://evil.example.test")
                .buildAsync(wsUri, new RecordingListener())
                .get(5, TimeUnit.SECONDS))
                .hasRootCauseMessage("Unexpected HTTP response status code 403");

        // 2. Connect Alice with matching same-origin header and immediately send a first frame
        // (verifies Micronaut buffers early frames while @ExecuteOn(BLOCKING) @OnOpen completes).
        var aliceListener = new RecordingListener();
        WebSocket aliceWs = httpClient.newWebSocketBuilder()
                .header("Authorization", "Bearer " + aliceKey)
                .header("Origin", "http://127.0.0.1:" + server.getPort())
                .buildAsync(wsUri, aliceListener)
                .get(5, TimeUnit.SECONDS);
        aliceWs.sendText("{\"op\":\"sub\",\"id\":\"imm-1\",\"dest\":\"/topic/presence\",\"ack\":true}", true).join();
        assertThat(aliceListener.poll(5)).isEqualTo("{\"op\":\"ack\",\"id\":\"imm-1\"}");

        var bobListener = new RecordingListener();
        WebSocket bobWs = httpClient.newWebSocketBuilder()
                .header("Authorization", "Bearer " + bobKey)
                .buildAsync(wsUri, bobListener)
                .get(5, TimeUnit.SECONDS);

        // Alice subscribed to /topic/presence, so within the 500ms batched broadcast window she
        // receives wsbob's online presence event (emitted as a JSON array batch)
        String bobOnlineEv = aliceListener.pollUntil(5, s -> s.contains("\"/topic/presence\"") && s.contains("\"username\":\"wsbob\""));
        assertThat(bobOnlineEv).isNotNull().contains("\"online\":true");

        // 3. Ping / pong heartbeat
        aliceWs.sendText("{\"op\":\"ping\"}", true).join();
        assertThat(aliceListener.poll(5)).isEqualTo("{\"op\":\"pong\"}");

        // 4. Public channel: both Alice and Bob can subscribe and receive zero-copy bench echo fan-out
        aliceWs.sendText("{\"op\":\"sub\",\"id\":\"pub-a\",\"dest\":\"/topic/channels/" + publicCh.id() + "\",\"ack\":true}", true).join();
        bobWs.sendText("{\"op\":\"sub\",\"id\":\"pub-b\",\"dest\":\"/topic/channels/" + publicCh.id() + "\",\"ack\":true}", true).join();
        assertThat(aliceListener.poll(5)).isEqualTo("{\"op\":\"ack\",\"id\":\"pub-a\"}");
        assertThat(bobListener.poll(5)).isEqualTo("{\"op\":\"ack\",\"id\":\"pub-b\"}");

        aliceWs.sendText("{\"op\":\"send\",\"dest\":\"/app/bench/" + publicCh.id() + "/echo\",\"body\":\"hello-netty\"}", true).join();
        assertThat(aliceListener.poll(5)).contains("\"dest\":\"/topic/channels/" + publicCh.id() + "\"").contains("hello-netty");
        assertThat(bobListener.poll(5)).contains("\"dest\":\"/topic/channels/" + publicCh.id() + "\"").contains("hello-netty");

        // 5. Private channel: Alice (member) succeeds; Bob (non-member) gets forbidden error and zero events
        aliceWs.sendText("{\"op\":\"sub\",\"id\":\"priv-a\",\"dest\":\"/topic/channels/" + privateCh.id() + "\",\"ack\":true}", true).join();
        assertThat(aliceListener.poll(5)).isEqualTo("{\"op\":\"ack\",\"id\":\"priv-a\"}");

        bobWs.sendText("{\"op\":\"sub\",\"id\":\"priv-b\",\"dest\":\"/topic/channels/" + privateCh.id() + "\",\"ack\":true}", true).join();
        assertThat(bobListener.poll(5)).contains("\"op\":\"err\"").contains("\"code\":\"forbidden\"");

        hub.broadcast("/topic/channels/" + privateCh.id(), Map.of("secret", "top-secret"));
        assertThat(aliceListener.poll(5)).contains("top-secret");
        assertThat(bobListener.pollMillis(200)).isNull();

        // 6. Conversation: Alice (member) succeeds; Bob (outsider) gets forbidden
        bobWs.sendText("{\"op\":\"sub\",\"id\":\"dm-b\",\"dest\":\"/topic/conversations/" + dm.id() + "\"}", true).join();
        assertThat(bobListener.poll(5)).contains("\"op\":\"err\"").contains("\"code\":\"forbidden\"");

        // 7. Live subscription revocation immediately cuts off Alice's private channel delivery
        assertThat(hub.revokeChannelSubscription(privateCh.id(), alice.id())).isEqualTo(1);
        hub.broadcast("/topic/channels/" + privateCh.id(), Map.of("secret", "after-kick"));
        assertThat(aliceListener.pollMillis(200)).isNull();

        // 8. Private user queues: delivered ONLY to the targeted user
        aliceWs.sendText("{\"op\":\"sub\",\"id\":\"qa\",\"dest\":\"/user/queue/channel-alerts\",\"ack\":true}", true).join();
        bobWs.sendText("{\"op\":\"sub\",\"id\":\"qb\",\"dest\":\"/user/queue/channel-alerts\",\"ack\":true}", true).join();
        assertThat(aliceListener.poll(5)).isEqualTo("{\"op\":\"ack\",\"id\":\"qa\"}");
        assertThat(bobListener.poll(5)).isEqualTo("{\"op\":\"ack\",\"id\":\"qb\"}");

        hub.sendToUser(alice.id(), "/user/queue/channel-alerts", Map.of("unread", 3));
        assertThat(aliceListener.poll(5)).contains("\"dest\":\"/user/queue/channel-alerts\"").contains("\"unread\":3");
        assertThat(bobListener.pollMillis(200)).isNull();

        // 9. Live ban eviction closes Bob's socket with 1008 Policy Violation AND broadcasts Bob OFFLINE
        assertThat(hub.closeAllForUser(bob.id(), WsHub.SUSPENDED_CLOSE)).isEqualTo(1);
        assertThat(bobListener.awaitCloseCode(5)).isEqualTo(1008);
        assertThat(aliceListener.poll(5)).contains("\"/topic/presence\"")
                .contains("\"username\":\"wsbob\"").contains("\"online\":false").contains("\"kind\":\"OFFLINE\"");

        // 10. Closing Alice cleans up all hub registries cleanly (zero leaks)
        aliceWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (hub.liveSessionCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(hub.liveSessionCount()).isZero();
        assertThat(hub.subscriberCount("/topic/channels/" + publicCh.id())).isZero();
    }

    private static final class RecordingListener implements WebSocket.Listener {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        private final CountDownLatch closed = new CountDownLatch(1);
        private final AtomicInteger closeCode = new AtomicInteger(-1);

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeCode.set(statusCode);
            closed.countDown();
            return null;
        }

        String poll(long seconds) throws InterruptedException {
            return messages.poll(seconds, TimeUnit.SECONDS);
        }

        String pollMillis(long ms) throws InterruptedException {
            return messages.poll(ms, TimeUnit.MILLISECONDS);
        }

        String pollUntil(long seconds, java.util.function.Predicate<String> match) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                long remMs = Math.max(10L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                String msg = messages.poll(remMs, TimeUnit.MILLISECONDS);
                if (msg != null && match.test(msg)) {
                    return msg;
                }
            }
            return null;
        }

        int awaitCloseCode(long seconds) throws InterruptedException {
            assertThat(closed.await(seconds, TimeUnit.SECONDS)).isTrue();
            return closeCode.get();
        }
    }
}
