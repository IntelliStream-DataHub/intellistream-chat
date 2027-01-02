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

package ai.intellistream.chat.config;

import com.sun.net.httpserver.HttpServer;
import io.micronaut.context.env.PropertySource;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.http.cookie.SameSite;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.http.simple.SimpleHttpRequest;
import io.micronaut.session.Session;
import io.micronaut.session.http.CookieHttpSessionIdGenerator;
import io.micronaut.session.http.HttpSessionConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VaultAndReplicaUnitTest {

    @Test
    void vaultDisabledIsNoOp() {
        assertThat(VaultBootstrap.loadPropertySource(k -> null)).isEmpty();
        assertThat(VaultBootstrap.loadPropertySource(Map.of("ichat.vault.enabled", "false")::get)).isEmpty();
    }

    @Test
    void vaultValidationFailsFastOnMisconfiguration(@TempDir Path tempDir) throws Exception {
        // Missing URI
        assertThatThrownBy(() -> VaultBootstrap.loadPropertySource(
                Map.of("ichat.vault.enabled", "true")::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ichat.vault.uri");

        // No credential
        assertThatThrownBy(() -> VaultBootstrap.loadPropertySource(
                Map.of("ichat.vault.enabled", "true", "ichat.vault.uri", "http://127.0.0.1:8200")::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no credential");

        // Ambiguous token + AppRole
        assertThatThrownBy(() -> VaultBootstrap.loadPropertySource(Map.of(
                "ichat.vault.enabled", "true",
                "ichat.vault.uri", "http://127.0.0.1:8200",
                "ichat.vault.token", "tok",
                "ichat.vault.role-id", "rid")::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("both set");

        // Both value and -file
        Path roleFile = Files.writeString(tempDir.resolve("role"), "rid\n");
        assertThatThrownBy(() -> VaultBootstrap.loadPropertySource(Map.of(
                "ichat.vault.enabled", "true",
                "ichat.vault.uri", "http://127.0.0.1:8200",
                "ichat.vault.role-id", "rid",
                "ichat.vault.role-id-file", roleFile.toString(),
                "ichat.vault.secret-id", "sid")::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("both set");

        // Empty -file
        Path emptyFile = Files.writeString(tempDir.resolve("empty"), "   \n");
        assertThatThrownBy(() -> VaultBootstrap.loadPropertySource(Map.of(
                "ichat.vault.enabled", "true",
                "ichat.vault.uri", "http://127.0.0.1:8200",
                "ichat.vault.role-id-file", emptyFile.toString(),
                "ichat.vault.secret-id", "sid")::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is empty");

        // Invalid mount/key paths (trailing slash, double slash, blank key)
        for (String badPath : java.util.List.of("secret/", "kv//chat", "kv/   ")) {
            assertThatThrownBy(() -> VaultBootstrap.loadPropertySource(Map.of(
                    "ichat.vault.enabled", "true",
                    "ichat.vault.uri", "http://127.0.0.1:8200",
                    "ichat.vault.path", badPath,
                    "ichat.vault.token", "tok")::get))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ichat.vault.path");
        }
    }

    @Test
    void vaultTokenAuthMapsAll23KeysAndCustomMount() throws Exception {
        AtomicReference<String> seenToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/kv/data/prod/chat", ex -> {
            seenToken.set(ex.getRequestHeaders().getFirst("X-Vault-Token"));
            String json = """
                    {
                      "data": {
                        "data": {
                          "db.url": "jdbc:postgresql://pg-primary:5432/chat",
                          "db.username": "chat_user",
                          "db.password": "chat_pass",
                          "db.replica-enabled": "true",
                          "db.replica-url": "jdbc:postgresql://pg-replica:5432/chat",
                          "db.replica-username": "chat_ro",
                          "db.replica-password": "ro_pass",
                          "keycloak.client-id": "ichat-prod",
                          "keycloak.client-secret": "kc-secret",
                          "keycloak.issuer-uri": "https://sso.example.com/realms/chat",
                          "mail.enabled": "true",
                          "mail.host": "email-smtp.eu-north-1.amazonaws.com",
                          "mail.port": "587",
                          "mail.username": "ses-user",
                          "mail.password": "ses-pass",
                          "mail.security": "STARTTLS",
                          "mail.ssl-trust": "smtp.internal",
                          "mail.from": "chat@example.com",
                          "mail.from-name": "IntelliStream",
                          "mail.subject": "[{app}] {count} new",
                          "mail.base-url": "https://chat.example.com",
                          "mail.default-unread-delay-minutes": "10",
                          "mail.default-repeat-delay-minutes": "60",
                          "stray.typo": "ignored"
                        }
                      }
                    }
                    """;
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            Map<String, String> cfg = Map.of(
                    "ichat.vault.enabled", "true",
                    "ichat.vault.uri", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "ichat.vault.path", "kv/prod/chat",
                    "ichat.vault.token", "s.test-token");
            Optional<PropertySource> opt = VaultBootstrap.loadPropertySource(cfg::get);
            assertThat(opt).isPresent();
            PropertySource ps = opt.get();
            assertThat(ps.getName()).isEqualTo(VaultBootstrap.SOURCE_NAME);
            assertThat(ps.getOrder()).isGreaterThan(0);
            assertThat(seenToken.get()).isEqualTo("s.test-token");

            assertThat(ps.get("datasources.default.url")).isEqualTo("jdbc:postgresql://pg-primary:5432/chat");
            assertThat(ps.get("datasources.default.username")).isEqualTo("chat_user");
            assertThat(ps.get("datasources.default.password")).isEqualTo("chat_pass");
            assertThat(ps.get("ichat.datasource.replica.enabled")).isEqualTo("true");
            assertThat(ps.get("ichat.datasource.replica.url")).isEqualTo("jdbc:postgresql://pg-replica:5432/chat");
            assertThat(ps.get("ichat.datasource.replica.username")).isEqualTo("chat_ro");
            assertThat(ps.get("ichat.datasource.replica.password")).isEqualTo("ro_pass");
            assertThat(ps.get("ichat.security.keycloak.client-id")).isEqualTo("ichat-prod");
            assertThat(ps.get("micronaut.security.oauth2.clients.keycloak.client-id")).isEqualTo("ichat-prod");
            assertThat(ps.get("micronaut.security.oauth2.clients.keycloak.client-secret")).isEqualTo("kc-secret");
            assertThat(ps.get("ichat.security.keycloak.issuer-uri")).isEqualTo("https://sso.example.com/realms/chat");
            assertThat(ps.get("ichat.mail.enabled")).isEqualTo("true");
            assertThat(ps.get("ichat.mail.host")).isEqualTo("email-smtp.eu-north-1.amazonaws.com");
            assertThat(ps.get("ichat.mail.port")).isEqualTo("587");
            assertThat(ps.get("ichat.mail.username")).isEqualTo("ses-user");
            assertThat(ps.get("ichat.mail.password")).isEqualTo("ses-pass");
            assertThat(ps.get("ichat.mail.security")).isEqualTo("STARTTLS");
            assertThat(ps.get("ichat.mail.ssl-trust")).isEqualTo("smtp.internal");
            assertThat(ps.get("ichat.mail.from")).isEqualTo("chat@example.com");
            assertThat(ps.get("ichat.mail.from-name")).isEqualTo("IntelliStream");
            assertThat(ps.get("ichat.mail.subject")).isEqualTo("[{app}] {count} new");
            assertThat(ps.get("ichat.mail.base-url")).isEqualTo("https://chat.example.com");
            assertThat(ps.get("ichat.mail.default-unread-delay-minutes")).isEqualTo("10");
            assertThat(ps.get("ichat.mail.default-repeat-delay-minutes")).isEqualTo("60");
            assertThat(ps.get("stray.typo")).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void vaultAppRoleFileCredentialsMintFetchAndRevokeSelf(@TempDir Path tempDir) throws Exception {
        Path roleFile = Files.writeString(tempDir.resolve("role_id"), "role-123\n");
        Path secretFile = Files.writeString(tempDir.resolve("secret_id"), "secret-456\n");

        AtomicBoolean revoked = new AtomicBoolean(false);
        AtomicReference<String> loginBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/auth/custom-ar/login", ex -> {
            loginBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = "{\"auth\":{\"client_token\":\"minted-tok-9\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.createContext("/v1/secret/data/intellistream-chat", ex -> {
            String tok = ex.getRequestHeaders().getFirst("X-Vault-Token");
            if (!"minted-tok-9".equals(tok)) {
                ex.sendResponseHeaders(403, -1);
                return;
            }
            byte[] bytes = "{\"data\":{\"data\":{\"db.password\":\"from-approle\"}}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.createContext("/v1/auth/token/revoke-self", ex -> {
            if ("minted-tok-9".equals(ex.getRequestHeaders().getFirst("X-Vault-Token"))) {
                revoked.set(true);
            }
            ex.sendResponseHeaders(204, -1);
        });
        server.start();
        try {
            Map<String, String> cfg = Map.of(
                    "ichat.vault.enabled", "true",
                    "ichat.vault.uri", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "ichat.vault.role-id-file", roleFile.toString(),
                    "ichat.vault.secret-id-file", secretFile.toString(),
                    "ichat.vault.approle-path", "/custom-ar/");
            Optional<PropertySource> opt = VaultBootstrap.loadPropertySource(cfg::get);
            assertThat(opt).isPresent();
            assertThat(opt.get().get("datasources.default.password")).isEqualTo("from-approle");
            assertThat(loginBody.get()).contains("\"role_id\":\"role-123\"").contains("\"secret_id\":\"secret-456\"");
            assertThat(revoked.get()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void vaultCliSysPropEnvPrecedence() {
        var cli = VaultBootstrap.parseCliArgs(new String[]{"--ichat.vault.enabled=true", "-Dichat.vault.path=a/b"});
        Map<String, String> sys = Map.of("ichat.vault.uri", "http://sys:8200", "ichat.vault.path", "sys/path");
        Map<String, String> env = Map.of("ICHAT_VAULT_URI", "http://env:8200", "ICHAT_VAULT_TOKEN", "env-tok");

        assertThat(VaultBootstrap.resolveSetting("ichat.vault.enabled", cli, sys::get, env::get)).isEqualTo("true");
        assertThat(VaultBootstrap.resolveSetting("ichat.vault.path", cli, sys::get, env::get)).isEqualTo("a/b");
        assertThat(VaultBootstrap.resolveSetting("ichat.vault.uri", cli, sys::get, env::get)).isEqualTo("http://sys:8200");
        assertThat(VaultBootstrap.resolveSetting("ichat.vault.token", cli, sys::get, env::get)).isEqualTo("env-tok");
    }

    @Test
    void readReplicaRoutingDataSourceDefersCheckoutAndRoutesByReadOnlyFlag() throws Exception {
        DataSource writer = mock(DataSource.class);
        DataSource reader = mock(DataSource.class);
        Connection writerConn = mock(Connection.class);
        Connection readerConn = mock(Connection.class);
        PreparedStatement stmt = mock(PreparedStatement.class);

        when(writer.getConnection()).thenReturn(writerConn);
        when(reader.getConnection()).thenReturn(readerConn);
        when(writerConn.prepareStatement("INSERT 1")).thenReturn(stmt);
        when(readerConn.prepareStatement("SELECT 1")).thenReturn(stmt);
        when(writerConn.getAutoCommit()).thenReturn(true);
        when(readerConn.getAutoCommit()).thenReturn(true);
        when(readerConn.isReadOnly()).thenReturn(true);

        var routing = new ReadReplicaRoutingDataSource(writer, reader);

        // 1. Empty transaction never checks out a physical connection from either pool
        Connection closedProxy = routing.getConnection();
        try (Connection empty = closedProxy) {
            empty.setReadOnly(true);
            empty.setAutoCommit(false);
            assertThat(empty.isReadOnly()).isTrue();
            assertThat(empty.getAutoCommit()).isFalse();
            assertThat((Object) empty.getWarnings()).isNull();
            empty.clearWarnings();
            empty.commit();
        }
        // Calling unwrap / isWrapperFor on an already-closed proxy throws SQLException without checking out a connection
        assertThatThrownBy(() -> closedProxy.isWrapperFor(java.sql.Wrapper.class))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> closedProxy.unwrap(java.sql.Wrapper.class))
                .isInstanceOf(SQLException.class);
        verify(writer, never()).getConnection();
        verify(reader, never()).getConnection();

        // 2. Read-only connection materializes on reader pool and suppresses post-tx setReadOnly(false)
        try (Connection ro = routing.getConnection()) {
            ro.setReadOnly(true);
            ro.setAutoCommit(false);
            ro.prepareStatement("SELECT 1");
            ro.commit();
            ro.setReadOnly(false);
        }
        verify(reader).getConnection();
        verify(readerConn, never()).setReadOnly(true);
        verify(readerConn, never()).setReadOnly(false);
        verify(readerConn).setAutoCommit(false);
        verify(readerConn).commit();
        verify(readerConn).close();
        verify(writer, never()).getConnection();

        // 2b. When replica pool is configured read-only=false, setReadOnly(true) IS forwarded
        Connection rwReaderConn = mock(Connection.class);
        when(reader.getConnection()).thenReturn(rwReaderConn);
        when(rwReaderConn.prepareStatement("SELECT 2")).thenReturn(stmt);
        when(rwReaderConn.getAutoCommit()).thenReturn(true);
        when(rwReaderConn.isReadOnly()).thenReturn(false);
        try (Connection ro = routing.getConnection()) {
            ro.setReadOnly(true);
            ro.prepareStatement("SELECT 2");
        }
        verify(rwReaderConn).setReadOnly(true);
        verify(rwReaderConn).close();

        // 3. Default / writable connection materializes on writer pool
        try (Connection rw = routing.getConnection()) {
            rw.setAutoCommit(false);
            rw.prepareStatement("INSERT 1");
            rw.commit();
        }
        verify(writer).getConnection();
        verify(writerConn).setAutoCommit(false);
        verify(writerConn).commit();
        verify(writerConn).close();
    }

    @Test
    void readReplicaRoutingDataSourceClosesPhysicalConnectionOnSetupFailure() throws Exception {
        DataSource writer = mock(DataSource.class);
        DataSource reader = mock(DataSource.class);
        Connection writerConn = mock(Connection.class);
        when(writer.getConnection()).thenReturn(writerConn);
        when(writerConn.getAutoCommit()).thenReturn(true);
        doThrow(new SQLException("boom")).when(writerConn).setAutoCommit(false);

        var routing = new ReadReplicaRoutingDataSource(writer, reader);
        try (Connection conn = routing.getConnection()) {
            conn.setAutoCommit(false);
            assertThatThrownBy(() -> conn.prepareStatement("SELECT 1"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("boom");
        }
        verify(writerConn).close();
    }

    @Test
    void trustedProxyHostResolverHonoursForwardedHeadersOnlyForTrustedPeers() {
        var serverConfig = new HttpServerConfiguration();
        var hostCfg = new HttpServerConfiguration.HostResolutionConfiguration();
        hostCfg.setProtocolHeader("X-Forwarded-Proto");
        hostCfg.setHostHeader("X-Forwarded-Host");
        hostCfg.setPortHeader("X-Forwarded-Port");
        hostCfg.setPortInHost(true);
        serverConfig.setHostResolution(hostCfg);
        var resolver = new TrustedProxyHttpHostResolver(serverConfig, null);

        // 1. Trusted loopback proxy -> honours X-Forwarded-Proto & X-Forwarded-Host
        HttpRequest<?> trustedReq = mock(HttpRequest.class);
        HttpHeaders trustedHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("Host", "127.0.0.1:8080")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "chat.example.com")
                .getHeaders();
        when(trustedReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54321));
        when(trustedReq.getHeaders()).thenReturn(trustedHeaders);
        when(trustedReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(trustedReq)).isEqualTo("https://chat.example.com");

        // 2. HAProxy style (Host + X-Forwarded-Proto: https, NO X-Forwarded-Host, Netty origin-form relative URI)
        HttpRequest<?> haproxyReq = mock(HttpRequest.class);
        HttpHeaders haproxyHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("Host", "haproxy.example.com")
                .header("X-Forwarded-Proto", "https")
                .getHeaders();
        when(haproxyReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54322));
        when(haproxyReq.getHeaders()).thenReturn(haproxyHeaders);
        when(haproxyReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(haproxyReq)).isEqualTo("https://haproxy.example.com");

        // 3. Multi-hop comma-separated X-Forwarded-* headers: rightmost (proxy-appended) hop wins
        //    so a client-injected leftmost value cannot spoof scheme/host/port.
        HttpRequest<?> multiHopReq = mock(HttpRequest.class);
        HttpHeaders multiHopHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("Host", "127.0.0.1:8080")
                .header("X-Forwarded-Proto", "http, https")
                .header("X-Forwarded-Host", "spoofed.evil, edge.example.com")
                .header("X-Forwarded-Port", "80, 8443")
                .getHeaders();
        when(multiHopReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54323));
        when(multiHopReq.getHeaders()).thenReturn(multiHopHeaders);
        when(multiHopReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(multiHopReq)).isEqualTo("https://edge.example.com:8443");

        HttpRequest<?> spoofedLeftHopReq = mock(HttpRequest.class);
        HttpHeaders spoofedLeftHopHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("Host", "127.0.0.1:8080")
                .header("X-Forwarded-Proto", "https, http")
                .header("X-Forwarded-Host", "evil.example.com, internal.lan")
                .header("X-Forwarded-Port", "8443, 8080")
                .getHeaders();
        when(spoofedLeftHopReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54323));
        when(spoofedLeftHopReq.getHeaders()).thenReturn(spoofedLeftHopHeaders);
        when(spoofedLeftHopReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(spoofedLeftHopReq)).isEqualTo("http://internal.lan:8080");

        // 4. Bracketed IPv6 host with embedded port + matching X-Forwarded-Port must not double port
        HttpRequest<?> ipv6Req = mock(HttpRequest.class);
        HttpHeaders ipv6Headers = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "[::1]:8443")
                .header("X-Forwarded-Port", "8443")
                .getHeaders();
        when(ipv6Req.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54324));
        when(ipv6Req.getHeaders()).thenReturn(ipv6Headers);
        when(ipv6Req.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(ipv6Req)).isEqualTo("https://[::1]:8443");

        // 5. Default port (443 for https) is omitted cleanly
        HttpRequest<?> defaultPortReq = mock(HttpRequest.class);
        HttpHeaders defaultPortHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "chat.example.com:443")
                .getHeaders();
        when(defaultPortReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54325));
        when(defaultPortReq.getHeaders()).thenReturn(defaultPortHeaders);
        when(defaultPortReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(defaultPortReq)).isEqualTo("https://chat.example.com");

        // 5b. X-Forwarded-Port overrides internal Host:port (matching Tomcat RemoteIpValve / ALB / SNI)
        HttpRequest<?> albReq = mock(HttpRequest.class);
        HttpHeaders albHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("Host", "chat.example.com:8080")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Port", "443")
                .getHeaders();
        when(albReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 54326));
        when(albReq.getHeaders()).thenReturn(albHeaders);
        when(albReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        assertThat(resolver.resolve(albReq)).isEqualTo("https://chat.example.com");

        // 5c. Malformed Host/X-Forwarded-Host characters (?, #, \, stray brackets, invalid IPv6) rejected
        for (String badHost : java.util.List.of(
                "bad[host", "example.com?x=1", "example.com#frag", "example.com\\foo",
                "[not-an-ip]", "[fe80::1%eth0]")) {
            HttpRequest<?> badReq = mock(HttpRequest.class);
            HttpHeaders badHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                    .header("Host", badHost)
                    .getHeaders();
            when(badReq.getRemoteAddress()).thenReturn(new InetSocketAddress("203.0.113.10", 54327));
            when(badReq.getHeaders()).thenReturn(badHeaders);
            assertThat(TrustedProxyHttpHostResolver.resolveRequestOrigin(badReq, hostCfg)).isEmpty();
        }

        // 6. Untrusted public peer -> ignores X-Forwarded-* and Forwarded completely
        HttpRequest<?> publicReq = mock(HttpRequest.class);
        HttpHeaders publicHeaders = new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                .header("Host", "chat.example.com:8080")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "evil.attacker")
                .header("Forwarded", "proto=https;host=evil.attacker")
                .getHeaders();
        when(publicReq.getRemoteAddress()).thenReturn(new InetSocketAddress("203.0.113.10", 54321));
        when(publicReq.getHeaders()).thenReturn(publicHeaders);
        when(publicReq.getUri()).thenReturn(java.net.URI.create("/oauth2/authorization/keycloak"));
        when(publicReq.isSecure()).thenReturn(false);
        assertThat(resolver.resolve(publicReq)).isEqualTo("http://chat.example.com:8080");
    }

    @Test
    void applicationYamlDefaultUrlsResolveWithBacktickEscaping() {
        try (var ctx = io.micronaut.context.ApplicationContext.builder().build()) {
            var env = ctx.getEnvironment().start();
            assertThat(env.getProperty("datasources.default.url", String.class))
                    .hasValue("jdbc:postgresql://localhost:5432/intellistream_chat");
            assertThat(env.getProperty("ichat.security.keycloak.issuer-uri", String.class))
                    .hasValue("http://localhost:8081/realms/ichat-realm");
        }
    }

    @Test
    void proxyAwareCookieSessionStrategyMarksSecureOnlyForHttpsOrTrustedProxy() {
        var config = new HttpSessionConfiguration();
        config.setCookieSameSite(SameSite.Strict);
        var generator = new CookieHttpSessionIdGenerator(config);
        var strategy = new ProxyAwareCookieSessionStrategy(config, generator);

        Session activeSession = mock(Session.class);
        when(activeSession.isExpired()).thenReturn(false);
        when(activeSession.getId()).thenReturn("sess-123");

        // Trusted loopback proxy with multi-hop X-Forwarded-Proto: http, https -> rightmost hop wins -> Secure=true
        HttpRequest<?> trustedHttps = mock(HttpRequest.class);
        when(trustedHttps.isSecure()).thenReturn(false);
        when(trustedHttps.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 12345));
        when(trustedHttps.getHeaders()).thenReturn(
                new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                        .header("X-Forwarded-Proto", "http, https")
                        .getHeaders());
        MutableHttpResponse<String> trustedResp = HttpResponse.ok("ok");
        strategy.encodeId(trustedHttps, trustedResp, activeSession);
        String trustedCookie = trustedResp.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(trustedCookie).contains("SESSION=").containsIgnoringCase("httponly")
                .contains("SameSite=Strict").contains("Secure");

        // Trusted loopback proxy with client-spoofed leftmost https and proxy-appended rightmost http -> Secure NOT set
        HttpRequest<?> spoofedHttps = mock(HttpRequest.class);
        when(spoofedHttps.isSecure()).thenReturn(false);
        when(spoofedHttps.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 12345));
        when(spoofedHttps.getHeaders()).thenReturn(
                new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                        .header("X-Forwarded-Proto", "https, http")
                        .getHeaders());
        MutableHttpResponse<String> spoofedResp = HttpResponse.ok("ok");
        strategy.encodeId(spoofedHttps, spoofedResp, activeSession);
        assertThat(spoofedResp.getHeaders().get(HttpHeaders.SET_COOKIE)).doesNotContain("Secure");

        // Untrusted public peer spoofing X-Forwarded-Proto: https -> Secure NOT set
        HttpRequest<?> untrustedSpoof = mock(HttpRequest.class);
        when(untrustedSpoof.isSecure()).thenReturn(false);
        when(untrustedSpoof.getRemoteAddress()).thenReturn(new InetSocketAddress("203.0.113.10", 12345));
        when(untrustedSpoof.getHeaders()).thenReturn(
                new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                        .header("X-Forwarded-Proto", "https")
                        .getHeaders());
        MutableHttpResponse<String> untrustedResp = HttpResponse.ok("ok");
        strategy.encodeId(untrustedSpoof, untrustedResp, activeSession);
        String untrustedCookie = untrustedResp.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(untrustedCookie).contains("SESSION=").containsIgnoringCase("httponly").doesNotContain("Secure");

        // Expired session clears cookie with Max-Age=0
        Session expiredSession = mock(Session.class);
        when(expiredSession.isExpired()).thenReturn(true);
        MutableHttpResponse<String> expiredResp = HttpResponse.ok("ok");
        strategy.encodeId(trustedHttps, expiredResp, expiredSession);
        assertThat(expiredResp.getHeaders().get(HttpHeaders.SET_COOKIE))
                .contains("Max-Age=0")
                .contains("Secure");
    }

    @Test
    void securityHeadersFilterHardensCookiesForMultiHopTrustedProxyAndIgnoresUntrustedPeer() {
        var filter = new SecurityHeadersFilter("https://auth.example.com/realms/ichat-realm");

        // Trusted proxy with comma-separated X-Forwarded-Proto (rightmost hop is https) -> HSTS + Secure appended
        HttpRequest<?> trustedReq = mock(HttpRequest.class);
        when(trustedReq.isSecure()).thenReturn(false);
        when(trustedReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 55555));
        when(trustedReq.getHeaders()).thenReturn(
                new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                        .header("X-Forwarded-Proto", "http, https")
                        .getHeaders());
        MutableHttpResponse<String> trustedResp = HttpResponse.ok("ok")
                .cookie(Cookie.of("OAUTH2_STATE", "abc").httpOnly(true));
        filter.addSecurityHeaders(trustedReq, trustedResp);
        assertThat(trustedResp.getHeaders().get("Strict-Transport-Security"))
                .isEqualTo("max-age=31536000; includeSubDomains");
        assertThat(trustedResp.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .singleElement().asString().contains("OAUTH2_STATE=abc").contains("Secure");

        // Trusted proxy where rightmost hop is http (leftmost https was client-injected) -> no HSTS, no Secure
        HttpRequest<?> downgradedReq = mock(HttpRequest.class);
        when(downgradedReq.isSecure()).thenReturn(false);
        when(downgradedReq.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 55555));
        when(downgradedReq.getHeaders()).thenReturn(
                new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                        .header("X-Forwarded-Proto", "https, http")
                        .getHeaders());
        MutableHttpResponse<String> downgradedResp = HttpResponse.ok("ok")
                .cookie(Cookie.of("OAUTH2_STATE", "abc").httpOnly(true));
        filter.addSecurityHeaders(downgradedReq, downgradedResp);
        assertThat(downgradedResp.getHeaders().get("Strict-Transport-Security")).isNull();
        assertThat(downgradedResp.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .singleElement().asString().contains("OAUTH2_STATE=abc").doesNotContain("Secure");

        // Untrusted public peer spoofing X-Forwarded-Proto: https -> no HSTS, no Secure appended
        HttpRequest<?> publicReq = mock(HttpRequest.class);
        when(publicReq.isSecure()).thenReturn(false);
        when(publicReq.getRemoteAddress()).thenReturn(new InetSocketAddress("203.0.113.10", 55555));
        when(publicReq.getHeaders()).thenReturn(
                new SimpleHttpRequest<>(io.micronaut.http.HttpMethod.GET, "/", null)
                        .header("X-Forwarded-Proto", "https")
                        .getHeaders());
        MutableHttpResponse<String> publicResp = HttpResponse.ok("ok")
                .cookie(Cookie.of("OAUTH2_STATE", "abc").httpOnly(true));
        filter.addSecurityHeaders(publicReq, publicResp);
        assertThat(publicResp.getHeaders().get("Strict-Transport-Security")).isNull();
        assertThat(publicResp.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .singleElement().asString().contains("OAUTH2_STATE=abc").doesNotContain("Secure");
    }

    @Test
    void mapToMicronautPropertiesDropsNullValues() {
        Map<String, Object> input = new HashMap<>();
        input.put("db.url", null);
        input.put("keycloak.client-id", null);
        input.put("keycloak.issuer-uri", null);
        input.put("db.username", "alice");
        assertThat(VaultBootstrap.mapToMicronautProperties(input))
                .containsOnly(Map.entry("datasources.default.username", "alice"));
    }
}
