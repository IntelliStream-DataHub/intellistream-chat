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

import ai.intellistream.chat.config.ReadReplicaRoutingDataSource;
import ai.intellistream.chat.config.VaultBootstrap;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.PropertySource;
import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;
import io.micronaut.http.HttpHeaders;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.transaction.SynchronousTransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end operational upgrade tests against real PostgreSQL 18:
 * Vault KV-v2 bootstrap property override, read-replica routing for {@code executeRead} vs
 * {@code executeWrite}, independent replica pool sizing, graceful boot with unreachable replica,
 * fail-fast blank replica URL check, and reverse-proxy HTTPS / non-standard port / {@code Secure}
 * cookie / OAuth2 {@code redirect_uri} handling.
 */
@Testcontainers
class Phase8OperationalIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_phase8")
            .withUsername("ichat")
            .withPassword("ichat");

    @Test
    @SuppressWarnings("unchecked")
    void vaultBootstrapReadReplicaRoutingAndReverseProxyHttpsWorkEndToEnd(@TempDir Path tempDir) throws Exception {
        HttpServer vault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vault.createContext("/v1/secret/data/intellistream-chat", ex -> {
            String json = """
                    {
                      "data": {
                        "data": {
                          "db.url": "%s",
                          "db.username": "%s",
                          "db.password": "%s",
                          "db.replica-enabled": "true",
                          "db.replica-url": "%s",
                          "keycloak.client-id": "vault-client",
                          "keycloak.client-secret": "vault-secret-123",
                          "keycloak.issuer-uri": "https://auth.example.com/realms/ichat-realm"
                        }
                      }
                    }
                    """.formatted(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), POSTGRES.getJdbcUrl());
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        vault.start();

        try {
            PropertySource vaultSource = VaultBootstrap.loadPropertySource(new String[]{
                    "--ichat.vault.enabled=true",
                    "--ichat.vault.uri=http://127.0.0.1:" + vault.getAddress().getPort(),
                    "--ichat.vault.token=test-vault-tok"
            }).orElseThrow();

            try (EmbeddedServer server = ApplicationContext.builder()
                    .properties(Map.ofEntries(
                            Map.entry("micronaut.server.port", -1),
                            Map.entry("datasources.default.url", "jdbc:postgresql://invalid-overridden-by-vault:5432/nope"),
                            Map.entry("ichat.datasource.replica.hikari.maximum-pool-size", 35),
                            Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                            Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                            Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                            Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                            Map.entry("ichat.link-previews.enabled", false),
                            Map.entry("ichat.cleanup.enabled", false),
                            Map.entry("ichat.moderation.purge-enabled", false),
                            Map.entry("ichat.mail.scheduler-enabled", false)))
                    .propertySources(vaultSource)
                    .start()
                    .getBean(EmbeddedServer.class)
                    .start()) {

                ApplicationContext ctx = server.getApplicationContext();

                // 1. Verify DataSource is wrapped in ReadReplicaRoutingDataSource with independent pool sizing
                DataSource raw = DelegatingDataSource.unwrapDataSource(ctx.getBean(DataSource.class));
                assertThat(raw).isInstanceOf(ReadReplicaRoutingDataSource.class);
                var routing = (ReadReplicaRoutingDataSource) raw;
                HikariDataSource writerPool = (HikariDataSource) routing.getWriterDataSource();
                HikariDataSource readerPool = (HikariDataSource) routing.getReaderDataSource();
                assertThat(writerPool.getPoolName()).isEqualTo("ichat-writer");
                assertThat(writerPool.getMaximumPoolSize()).isEqualTo(20);
                assertThat(readerPool.getPoolName()).isEqualTo("ichat-reader");
                assertThat(readerPool.getMaximumPoolSize()).isEqualTo(35);
                assertThat(readerPool.isReadOnly()).isTrue();

                // 2. Verify executeRead routes to reader (Postgres transaction_read_only = on)
                //    and executeWrite routes to writer (Postgres transaction_read_only = off)
                SynchronousTransactionManager<Connection> txManager =
                        ctx.getBean(SynchronousTransactionManager.class);
                String readTxMode = txManager.executeRead(status -> queryTransactionReadOnly(status.getConnection()));
                String writeTxMode = txManager.executeWrite(status -> queryTransactionReadOnly(status.getConnection()));
                assertThat(readTxMode).isEqualTo("on");
                assertThat(writeTxMode).isEqualTo("off");

                // 3. Verify /actuator/health probes both primary and replica and returns 200 UP
                HttpClient noRedirect = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
                String base = "http://127.0.0.1:" + server.getPort();
                HttpResponse<String> health = noRedirect.send(
                        HttpRequest.newBuilder(URI.create(base + "/actuator/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(health.statusCode()).isEqualTo(200);
                assertThat(health.body()).contains("\"UP\"");

                // 4. Verify trusted reverse-proxy X-Forwarded-Proto: https + X-Forwarded-Host
                // 4a. Landing page behind HTTPS proxy -> HSTS + Secure XSRF-TOKEN
                HttpResponse<String> landing = noRedirect.send(
                        HttpRequest.newBuilder(URI.create(base + "/"))
                                .header("X-Forwarded-Proto", "https")
                                .header("X-Forwarded-Host", "chat.example.com")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(landing.statusCode()).isEqualTo(200);
                assertThat(landing.headers().firstValue("Strict-Transport-Security"))
                        .hasValue("max-age=31536000; includeSubDomains");
                List<String> landingCookies = landing.headers().allValues(HttpHeaders.SET_COOKIE);
                assertThat(landingCookies).anyMatch(c -> c.startsWith("XSRF-TOKEN=") && c.contains("Secure"));

                // 4b. Unauthenticated /channels behind HTTPS proxy -> ORIGINAL_URI cookie is Secure
                HttpResponse<String> channelsRedirect = noRedirect.send(
                        HttpRequest.newBuilder(URI.create(base + "/channels"))
                                .header("Accept", "text/html")
                                .header("X-Forwarded-Proto", "https")
                                .header("X-Forwarded-Host", "chat.example.com")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(channelsRedirect.statusCode()).isEqualTo(303);
                assertThat(channelsRedirect.headers().allValues(HttpHeaders.SET_COOKIE))
                        .anyMatch(c -> c.startsWith("ORIGINAL_URI=") && c.contains("Secure"));

                // 4c. OAuth2 login start behind non-standard port proxy (X-Forwarded-Host: host:8443
                //     + X-Forwarded-Port: 8443) must NOT double the port, and marks ALL cookies Secure
                HttpResponse<String> oauthStart = noRedirect.send(
                        HttpRequest.newBuilder(URI.create(base + "/oauth2/authorization/keycloak"))
                                .header("X-Forwarded-Proto", "https")
                                .header("X-Forwarded-Host", "chat.example.com:8443")
                                .header("X-Forwarded-Port", "8443")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(oauthStart.statusCode()).isIn(302, 303);
                String location = oauthStart.headers().firstValue(HttpHeaders.LOCATION).orElse("");
                assertThat(location)
                        .startsWith("https://auth.example.com/realms/ichat-realm/protocol/openid-connect/auth")
                        .contains("client_id=vault-client")
                        .contains("redirect_uri=https%3A%2F%2Fchat.example.com%3A8443%2Flogin%2Foauth2%2Fcode%2Fkeycloak")
                        .doesNotContain("8443%3A8443");
                List<String> oauthCookies = oauthStart.headers().allValues(HttpHeaders.SET_COOKIE);
                assertThat(oauthCookies).isNotEmpty();
                assertThat(oauthCookies).allSatisfy(cookie ->
                        assertThat(cookie.toLowerCase()).contains("secure"));

                // 4d. HAProxy-style proxy (X-Forwarded-Proto: https, NO X-Forwarded-Host) falls back to Host
                //     and multi-hop comma-separated X-Forwarded-* takes the rightmost (proxy-appended) hop
                HttpResponse<String> haproxyOauth = noRedirect.send(
                        HttpRequest.newBuilder(URI.create(base + "/oauth2/authorization/keycloak"))
                                .header("X-Forwarded-Proto", "http, https")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(haproxyOauth.statusCode()).isIn(302, 303);
                String haproxyLoc = haproxyOauth.headers().firstValue(HttpHeaders.LOCATION).orElse("");
                assertThat(haproxyLoc)
                        .contains("redirect_uri=https%3A%2F%2F127.0.0.1%3A" + server.getPort()
                                + "%2Flogin%2Foauth2%2Fcode%2Fkeycloak");

                // Client-injected leftmost https cannot override proxy-appended rightmost http
                HttpResponse<String> spoofedLeftProto = noRedirect.send(
                        HttpRequest.newBuilder(URI.create(base + "/oauth2/authorization/keycloak"))
                                .header("X-Forwarded-Proto", "https, http")
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(spoofedLeftProto.statusCode()).isIn(302, 303);
                String spoofedLoc = spoofedLeftProto.headers().firstValue(HttpHeaders.LOCATION).orElse("");
                assertThat(spoofedLoc)
                        .contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A" + server.getPort()
                                + "%2Flogin%2Foauth2%2Fcode%2Fkeycloak");
            }
        } finally {
            vault.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void unreachableReadReplicaDoesNotCrashBootAndHealthReportsDown(@TempDir Path tempDir) throws Exception {
        try (EmbeddedServer server = ApplicationContext.run(EmbeddedServer.class, Map.ofEntries(
                Map.entry("micronaut.server.port", -1),
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.datasource.replica.enabled", "true"),
                Map.entry("ichat.datasource.replica.url", "jdbc:postgresql://127.0.0.1:1/unreachable"),
                Map.entry("ichat.datasource.replica.hikari.connection-timeout", 500),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                Map.entry("micronaut.security.oauth2.enabled", "false"),
                Map.entry("ichat.link-previews.enabled", "false"),
                Map.entry("ichat.cleanup.enabled", "false"),
                Map.entry("ichat.moderation.purge-enabled", "false"),
                Map.entry("ichat.mail.scheduler-enabled", "false")))) {

            // Primary writes still work despite unreachable replica at boot
            SynchronousTransactionManager<Connection> txManager =
                    server.getApplicationContext().getBean(SynchronousTransactionManager.class);
            String writeMode = txManager.executeWrite(status -> queryTransactionReadOnly(status.getConnection()));
            assertThat(writeMode).isEqualTo("off");

            // Health reports 503 DOWN because the replica pool cannot be reached
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> health = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/actuator/health"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(503);
            assertThat(health.body()).contains("\"DOWN\"");
        }
    }

    @Test
    void readReplicaDisabledLeavesDataSourceUnwrapped(@TempDir Path tempDir) {
        try (ApplicationContext ctx = ApplicationContext.run(Map.ofEntries(
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.datasource.replica.enabled", "false"),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                Map.entry("micronaut.security.oauth2.enabled", "false"),
                Map.entry("ichat.link-previews.enabled", "false"),
                Map.entry("ichat.cleanup.enabled", "false"),
                Map.entry("ichat.moderation.purge-enabled", "false"),
                Map.entry("ichat.mail.scheduler-enabled", "false")))) {
            DataSource raw = DelegatingDataSource.unwrapDataSource(ctx.getBean(DataSource.class));
            assertThat(raw).isInstanceOf(HikariDataSource.class);
            assertThat(raw).isNotInstanceOf(ReadReplicaRoutingDataSource.class);
        }
    }

    @Test
    void readReplicaEnabledWithoutUrlFailsFastOnStartup() {
        assertThatThrownBy(() -> {
            try (ApplicationContext ctx = ApplicationContext.run(Map.of(
                    "datasources.default.url", POSTGRES.getJdbcUrl(),
                    "datasources.default.username", POSTGRES.getUsername(),
                    "datasources.default.password", POSTGRES.getPassword(),
                    "ichat.datasource.replica.enabled", "true",
                    "ichat.datasource.replica.url", "   ",
                    "micronaut.security.oauth2.enabled", "false",
                    "ichat.link-previews.enabled", "false",
                    "ichat.cleanup.enabled", "false",
                    "ichat.moderation.purge-enabled", "false",
                    "ichat.mail.scheduler-enabled", "false"))) {
                ctx.getBean(DataSource.class);
            }
        }).hasRootCauseInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("ichat.datasource.replica.url is not set");
    }

    private static String queryTransactionReadOnly(Connection conn) {
        try (PreparedStatement ps = conn.prepareStatement("SHOW transaction_read_only");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : "";
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
