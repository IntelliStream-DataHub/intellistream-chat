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

package ai.intellistream.chat.moderation;

import ai.intellistream.chat.calls.CallBusyException;
import ai.intellistream.chat.calls.CallEndReason;
import ai.intellistream.chat.calls.CallMedia;
import ai.intellistream.chat.calls.CallProperties;
import ai.intellistream.chat.calls.CallRegistry;
import ai.intellistream.chat.calls.CallState;
import ai.intellistream.chat.calls.TurnCredentialService;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.mail.EmailNotificationFormatter;
import ai.intellistream.chat.mcp.McpProtocol;
import ai.intellistream.chat.secretshare.ClientAddress;
import ai.intellistream.chat.secretshare.ClientSummary;
import ai.intellistream.chat.secretshare.SecretCodec;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Phase6bUnitTest {

    @Test
    void secretCodecAddressAndClientSummary() {
        String id = SecretCodec.newPublicId();
        assertThat(SecretCodec.isPublicId(id)).isTrue();
        assertThat(SecretCodec.isPublicId("short")).isFalse();

        byte[] rawPayload = new byte[SecretCodec.PAYLOAD_OVERHEAD + 5];
        rawPayload[0] = SecretCodec.PAYLOAD_VERSION;
        String encPayload = SecretCodec.encode(rawPayload);
        assertThat(SecretCodec.decodePayload(encPayload, 100)).isEqualTo(rawPayload);

        byte[] rawVerifier = new byte[SecretCodec.VERIFIER_BYTES];
        rawVerifier[0] = 42;
        String encVerifier = SecretCodec.encode(rawVerifier);
        assertThat(SecretCodec.verifierHash(encVerifier)).hasSize(32);
        assertThat(SecretCodec.verifierHashOrNull("bad")).isNull();

        assertThat(ClientAddress.literalOrNull("192.0.2.10")).isEqualTo("192.0.2.10");
        assertThat(ClientAddress.literalOrNull("[2001:db8::1]")).isEqualTo("2001:db8:0:0:0:0:0:1");
        assertThat(ClientAddress.literalOrNull("not-an-ip")).isNull();

        assertThat(ClientSummary.of("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"))
                .isEqualTo("Firefox on Windows");
    }

    @Test
    void callRegistryStateMachineAndTurnCredentials() {
        long t = Tenant.DEFAULT_TENANT_ID;
        var now = Instant.parse("2026-06-01T12:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var registry = new CallRegistry(clock);

        var call = registry.invite(t, 10L, 1L, "alice", 2L, "bob", CallMedia.VIDEO, "sess-a");
        assertThat(call.state()).isEqualTo(CallState.RINGING);
        assertThat(registry.isSessionInCall("sess-a")).isTrue();
        assertThatThrownBy(() -> registry.invite(t, 11L, 3L, "carol", 2L, "bob", CallMedia.AUDIO, "sess-c"))
                .isInstanceOf(CallBusyException.class);

        var accepted = registry.accept(t, call.id(), 2L, "sess-b").orElseThrow();
        assertThat(accepted.state()).isEqualTo(CallState.ACTIVE);
        assertThat(registry.isSessionInCall("sess-b")).isTrue();

        var ended = registry.endForSession("sess-b", CallEndReason.DISCONNECTED);
        assertThat(ended).hasSize(1);
        assertThat(ended.getFirst().endReason()).isEqualTo(CallEndReason.DISCONNECTED);
        assertThat(registry.current(1L)).isEmpty();

        var props = new CallProperties();
        props.setTurnUrls(List.of("turn:turn.example.com:3478?transport=udp"));
        props.setTurnSecret("super-secret-turn-key");
        props.setCredentialTtl(Duration.ofMinutes(10));
        assertThat(props.isConfigured()).isTrue();
        var cred = new TurnCredentialService(props, clock).mint("alice");
        assertThat(cred.username()).isEqualTo((now.getEpochSecond() + 600) + ":alice");
        assertThat(cred.credential()).isNotBlank();
    }

    @Test
    void emailFormatterEscapesHtmlAndSanitizesHeaders() {
        var formatted = EmailNotificationFormatter.format(
                "[{app}] {count} unread in #{channel}",
                "Chat\r\nBcc: evil@example.com",
                42L,
                "ops <script>",
                2,
                false,
                List.of(new EmailNotificationFormatter.Snippet("Alice <b>", "alice",
                        "Deploy <img src=x onerror=alert(1)>", Instant.parse("2026-06-01T10:00:00Z"))),
                ZoneId.of("UTC"),
                "https://chat.example.com");
        assertThat(formatted.subject()).doesNotContain("\r").doesNotContain("\n");
        assertThat(formatted.htmlBody()).doesNotContain("<script>").doesNotContain("<img src=x");
        assertThat(formatted.htmlBody()).contains("&lt;script&gt;").contains("https://chat.example.com/channels/42");
    }

    @Test
    void mcpProtocolPreservesNumericIdsWithoutStringSerialization() {
        var resp = McpProtocol.resultResponse(42L, Map.of("total", 7L));
        String json = McpProtocol.writeJson(McpProtocol.WIRE_MAPPER, resp);
        assertThat(json).contains("\"id\":42").contains("\"total\":7");
        assertThat(json).doesNotContain("\"id\":\"42\"");
    }

    @Test
    void keycloakAdminClientDisabledAndMockedWriteThrough() throws Exception {
        var mapper = JsonMapper.createDefault();
        var disabled = new KeycloakAdminClient(false, "", "", "", "", 1000, null, mapper, System::nanoTime);
        assertThat(disabled.isConfigured()).isFalse();
        assertThat(disabled.disableAndLogout("sub-1").notConfigured()).isTrue();

        var tokenCalls = new AtomicInteger();
        var putCalls = new AtomicInteger();
        var logoutCalls = new AtomicInteger();
        var lastPutBody = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/realms/ichat-realm/protocol/openid-connect/token", ex -> {
            int n = tokenCalls.incrementAndGet();
            byte[] b = ("{\"access_token\":\"tok-" + n + "\",\"expires_in\":300}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        server.createContext("/admin/realms/ichat-realm/users/sub-1", ex -> {
            if ("GET".equals(ex.getRequestMethod())) {
                byte[] b = "{\"id\":\"sub-1\",\"username\":\"bob\",\"enabled\":true,\"createdTimestamp\":1700000000000}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                try (var os = ex.getResponseBody()) { os.write(b); }
            } else if ("PUT".equals(ex.getRequestMethod())) {
                putCalls.incrementAndGet();
                lastPutBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                ex.sendResponseHeaders(204, -1);
                ex.close();
            } else if ("POST".equals(ex.getRequestMethod()) && ex.getRequestURI().getPath().endsWith("/logout")) {
                logoutCalls.incrementAndGet();
                ex.sendResponseHeaders(204, -1);
                ex.close();
            }
        });
        server.start();
        try (var http = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var kc = new KeycloakAdminClient(true, base + "/realms/ichat-realm", "ichat-client", "sec",
                    "", 2000, http, mapper, System::nanoTime);
            var res = kc.disableAndLogout("sub-1");
            assertThat(res.applied()).isTrue();
            assertThat(tokenCalls.get()).isEqualTo(1);
            assertThat(putCalls.get()).isEqualTo(1);
            assertThat(logoutCalls.get()).isEqualTo(1);
            assertThat(lastPutBody.get()).contains("\"createdTimestamp\":1700000000000")
                    .contains("\"enabled\":false");
        } finally {
            server.stop(0);
        }
    }
}
