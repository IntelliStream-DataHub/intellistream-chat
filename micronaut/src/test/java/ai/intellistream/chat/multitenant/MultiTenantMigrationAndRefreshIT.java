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

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.BrowserClient;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.MockKeycloakServer;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.OrgSpec;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.RecordingWs;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.TokenEndpointReply;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.BearerJwtClientValidator;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.TenantContextBinder;
import ai.intellistream.chat.security.TenantResolutionFilter;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.TenantService;
import ai.intellistream.chat.web.SessionProbeController;
import io.micronaut.context.ApplicationContext;
import io.micronaut.core.convert.ArgumentConversionContext;
import io.micronaut.core.convert.ConversionContext;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.json.JsonMapper;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.token.MapClaims;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ACME_ORG_ID;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ACME_SLUG;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ALICE_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.CLIENT_SECRET;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.GLOBEX_ORG_ID;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.GLOBEX_SLUG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration tests against real PostgreSQL 18 covering:
 * <ol>
 *   <li>Live V21 -&gt; V22 in-place Flyway upgrade with pre-populated single-tenant rows,
 *       {@code tenant_id = 1} backfill, {@code ICHAT_DEFAULT_ORG_ID} relinking of tenant #1 on
 *       first login, and Postgres composite FK rejection of cross-tenant inserts.</li>
 *   <li>{@code OidcSessionRefreshService} back-channel refresh lifecycle (admin demotion, org
 *       removal revoking API keys &amp; closing WS sessions, and {@code 400 invalid_grant} session
 *       invalidation) plus {@link TenantContextBinder} pre/post-filter binding invariants.</li>
 * </ol>
 */
@Testcontainers
class MultiTenantMigrationAndRefreshIT {

    @Container
    static final PostgreSQLContainer MIGRATION_PG = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_v21_upgrade")
            .withUsername("ichat")
            .withPassword("ichat");

    @Container
    static final PostgreSQLContainer REFRESH_PG = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_oidc_refresh")
            .withUsername("ichat")
            .withPassword("ichat");

    @Test
    void upgradesV21DatabaseInPlaceRelinksDefaultOrgAndEnforcesCompositeForeignKeys(@TempDir Path tempDir)
            throws Exception {
        String jdbcUrl = MIGRATION_PG.getJdbcUrl();
        String dbUser = MIGRATION_PG.getUsername();
        String dbPass = MIGRATION_PG.getPassword();

        // 1. Migrate a brand-new Postgres 18 database to V21 ONLY
        var v21Result = Flyway.configure()
                .dataSource(jdbcUrl, dbUser, dbPass)
                .locations("classpath:db/migration")
                .target("21")
                .load()
                .migrate();
        assertThat(v21Result.migrationsExecuted).isEqualTo(21);

        long legacyUserId;
        long legacyChannelId;
        long legacyMessageId;
        long legacyAttachmentId;
        long legacyApiKeyId;

        // 2. Populate realistic pre-V22 single-tenant rows
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass);
             Statement st = conn.createStatement()) {
            st.executeUpdate("UPDATE app_settings SET title = 'Legacy Single Tenant' WHERE id = 1");

            legacyUserId = insertReturningId(conn, """
                    INSERT INTO users (subject, username, email, email_verified, display_name, admin)
                    VALUES ('legacy-sub-1', 'legacyalice', 'legacy@acme.example', true, 'Legacy Alice', true)
                    RETURNING id""");
            st.executeUpdate("INSERT INTO user_storage (user_id, bytes_used) VALUES (" + legacyUserId + ", 1024)");

            legacyChannelId = insertReturningId(conn, """
                    INSERT INTO channels (slug, name, description, type, created_by)
                    VALUES ('legacy-general', 'Legacy General', 'Upgraded room', 'PUBLIC', %d)
                    RETURNING id""".formatted(legacyUserId));
            st.executeUpdate("INSERT INTO channel_members (channel_id, user_id, role) VALUES ("
                    + legacyChannelId + ", " + legacyUserId + ", 'ADMIN')");

            legacyMessageId = insertReturningId(conn, """
                    INSERT INTO messages (channel_id, author_id, body_markdown)
                    VALUES (%d, %d, 'Pre-V22 message body')
                    RETURNING id""".formatted(legacyChannelId, legacyUserId));

            legacyAttachmentId = insertReturningId(conn, """
                    INSERT INTO attachments (message_id, filename, content_type, size_bytes, storage_key)
                    VALUES (%d, 'legacy.txt', 'text/plain', 42, 'flat-legacy-key-1')
                    RETURNING id""".formatted(legacyMessageId));

            legacyApiKeyId = insertReturningId(conn, """
                    INSERT INTO api_keys (user_id, name, key_prefix, key_hash, expires_at)
                    VALUES (%d, 'legacy-bot', 'ichat_LEG1', '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef', now() + interval '7 days')
                    RETURNING id""".formatted(legacyUserId));
        }

        // 3. Apply V22 in-place on the populated V21 database (pinned to target 22 so future V23+
        //    migrations apply in step 5 without breaking this assertion)
        var v22Result = Flyway.configure()
                .dataSource(jdbcUrl, dbUser, dbPass)
                .locations("classpath:db/migration")
                .target("22")
                .load()
                .migrate();
        assertThat(v22Result.migrationsExecuted).isEqualTo(1);

        // 4. Verify backfill to tenant_id = 1, dropped DEFAULT 1, and composite FK enforcement
        try (Connection conn = DriverManager.getConnection(jdbcUrl, dbUser, dbPass)) {
            assertThat(queryLong(conn, "SELECT tenant_id FROM users WHERE id = ?", legacyUserId)).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT tenant_id FROM user_storage WHERE user_id = ?", legacyUserId)).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT tenant_id FROM channels WHERE id = ?", legacyChannelId)).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT tenant_id FROM channel_members WHERE channel_id = ? AND user_id = ?",
                    legacyChannelId, legacyUserId)).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT tenant_id FROM messages WHERE id = ?", legacyMessageId)).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT tenant_id FROM attachments WHERE id = ?", legacyAttachmentId)).isEqualTo(1L);
            assertThat(queryLong(conn, "SELECT tenant_id FROM api_keys WHERE id = ?", legacyApiKeyId)).isEqualTo(1L);
            assertThat(queryString(conn, "SELECT title FROM app_settings WHERE tenant_id = 1"))
                    .isEqualTo("Legacy Single Tenant");

            // Dropping DEFAULT 1 means omitted tenant_id fails with not_null_violation (23502)
            assertSqlState(conn, "23502",
                    "INSERT INTO users (subject, username, display_name) VALUES ('no-t-sub', 'notenant', 'No Tenant')");

            // Insert tenant 2 + tenant 2 user & channel to test Postgres composite FKs directly
            long tenant2Id = insertReturningId(conn, """
                    INSERT INTO tenants (keycloak_org_id, slug, name, active)
                    VALUES ('org-fk-check-2', 'fk-tenant-2', 'FK Tenant 2', true)
                    RETURNING id""");
            assertThat(tenant2Id).isGreaterThanOrEqualTo(2L);

            long tenant2UserId = insertReturningId(conn, """
                    INSERT INTO users (tenant_id, subject, username, display_name)
                    VALUES (%d, 'sub-t2', 't2user', 'Tenant 2 User')
                    RETURNING id""".formatted(tenant2Id));
            long tenant2ChannelId = insertReturningId(conn, """
                    INSERT INTO channels (tenant_id, slug, name, type, created_by)
                    VALUES (%d, 't2-room', 'T2 Room', 'PUBLIC', %d)
                    RETURNING id""".formatted(tenant2Id, tenant2UserId));

            // Cross-tenant channel_members insert -> 23503 foreign_key_violation
            assertSqlState(conn, "23503",
                    "INSERT INTO channel_members (tenant_id, channel_id, user_id, role) VALUES ("
                            + tenant2Id + ", " + tenant2ChannelId + ", " + legacyUserId + ", 'MEMBER')");

            // Cross-tenant messages insert (tenant 1 channel + tenant 2 author) -> 23503 foreign_key_violation
            assertSqlState(conn, "23503",
                    "INSERT INTO messages (tenant_id, channel_id, author_id, body_markdown) VALUES (1, "
                            + legacyChannelId + ", " + tenant2UserId + ", 'cross-tenant msg')");

            // Cross-tenant api_keys insert (tenant 2 key pointing at tenant 1 user) -> 23503 foreign_key_violation
            assertSqlState(conn, "23503",
                    "INSERT INTO api_keys (tenant_id, user_id, name, key_prefix, key_hash, expires_at) VALUES ("
                            + tenant2Id + ", " + legacyUserId
                            + ", 'bad-key', 'ichat_BAD1', 'ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff', now() + interval '7 days')");
        }

        // 5. Boot real Micronaut app with ICHAT_DEFAULT_ORG_ID configured -> verifies relink of tenant 1
        try (ApplicationContext ctx = ApplicationContext.run(Map.ofEntries(
                Map.entry("datasources.default.url", jdbcUrl),
                Map.entry("datasources.default.username", dbUser),
                Map.entry("datasources.default.password", dbPass),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.enabled", false),
                Map.entry("ichat.tenancy.default-org-id", ACME_ORG_ID),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene-mig").toString()),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att-mig").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av-mig").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br-mig").toString()),
                Map.entry("ichat.link-previews.enabled", false),
                Map.entry("ichat.cleanup.enabled", false),
                Map.entry("ichat.moderation.purge-enabled", false),
                Map.entry("ichat.mail.scheduler-enabled", false),
                Map.entry("ichat.write-behind.enabled", false)))) {

            var tenantService = ctx.getBean(TenantService.class);
            var appSettings = ctx.getBean(AppSettingsService.class);

            // An unrelated org (globex) MUST NOT steal tenant 1 when default-org-id is ACME_ORG_ID
            Tenant globex = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(GLOBEX_ORG_ID, GLOBEX_SLUG, List.of("/members")));
            assertThat(globex.id()).isGreaterThan(1L);

            // First login for configured ICHAT_DEFAULT_ORG_ID relinks tenant 1 in place, preserving V21 data!
            Tenant relinkedAcme = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(ACME_ORG_ID, ACME_SLUG, List.of("/workspace-admins")));
            assertThat(relinkedAcme.id()).isEqualTo(Tenant.DEFAULT_TENANT_ID);
            assertThat(relinkedAcme.keycloakOrgId()).isEqualTo(ACME_ORG_ID);
            assertThat(relinkedAcme.slug()).isEqualTo(ACME_SLUG);
            assertThat(appSettings.current(Tenant.DEFAULT_TENANT_ID).title()).isEqualTo("Legacy Single Tenant");
        }
    }

    @Test
    void refreshesOidcMembershipsRevokesDroppedOrgResourcesInvalidatesOnInvalidGrantAndBindsTenantContext(
            @TempDir Path tempDir) throws Exception {
        try (MockKeycloakServer keycloak = new MockKeycloakServer();
             EmbeddedServer server = ApplicationContext.run(EmbeddedServer.class, Map.ofEntries(
                     Map.entry("micronaut.server.port", -1),
                     Map.entry("datasources.default.url", REFRESH_PG.getJdbcUrl()),
                     Map.entry("datasources.default.username", REFRESH_PG.getUsername()),
                     Map.entry("datasources.default.password", REFRESH_PG.getPassword()),
                     Map.entry("ichat.security.keycloak.issuer-uri", keycloak.issuerUri()),
                     Map.entry("micronaut.security.oauth2.enabled", true),
                     Map.entry("micronaut.security.oauth2.clients.keycloak.client-secret", CLIENT_SECRET),
                     Map.entry("ichat.security.oidc.org-refresh-interval", "5m"),
                     Map.entry("ichat.test.mt-probe", "true"),
                     Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene-ref").toString()),
                     Map.entry("ichat.attachments.dir", tempDir.resolve("att-ref").toString()),
                     Map.entry("ichat.avatars.dir", tempDir.resolve("av-ref").toString()),
                     Map.entry("ichat.branding.dir", tempDir.resolve("br-ref").toString()),
                     Map.entry("ichat.link-previews.enabled", false),
                     Map.entry("ichat.cleanup.enabled", false),
                     Map.entry("ichat.moderation.purge-enabled", false),
                     Map.entry("ichat.mail.scheduler-enabled", false),
                     Map.entry("ichat.write-behind.enabled", false)))) {

            var ctx = server.getApplicationContext();
            var tenantService = ctx.getBean(TenantService.class);
            var userRepo = ctx.getBean(UserRepository.class);
            var apiKeyService = ctx.getBean(ApiKeyService.class);
            var binder = ctx.getBean(TenantContextBinder.class);
            var jsonMapper = ctx.getBean(JsonMapper.class);

            int port = server.getPort();
            String baseUrl = "http://127.0.0.1:" + port;
            var rawHttp = HttpClient.newHttpClient();

            // -----------------------------------------------------------------
            // 1. TenantContextBinder pre/post-filter binding contract
            //    Uses real compiled controller parameter metadata from SessionProbeController.
            // -----------------------------------------------------------------
            var probeDef = ctx.getBeanDefinition(SessionProbeController.class);
            @SuppressWarnings("unchecked")
            Argument<TenantContext> requiredArg = (Argument<TenantContext>) probeDef
                    .getRequiredMethod("me", Authentication.class, TenantContext.class)
                    .getArguments()[1];
            @SuppressWarnings("unchecked")
            Argument<TenantContext> nullableArg = (Argument<TenantContext>) probeDef
                    .getRequiredMethod("session", Authentication.class, TenantContext.class)
                    .getArguments()[1];
            assertThat(requiredArg.isNullable()).isFalse();
            assertThat(nullableArg.isNullable()).isTrue();
            ArgumentConversionContext<TenantContext> reqCtx = ConversionContext.of(requiredArg);
            ArgumentConversionContext<TenantContext> nullCtx = ConversionContext.of(nullableArg);

            // Before TenantResolutionFilter runs: unsatisfied for both required and @Nullable
            var preFilterReq = HttpRequest.GET("/api/session");
            assertThat(binder.bind(reqCtx, preFilterReq).isSatisfied()).isFalse();
            assertThat(binder.bind(nullCtx, preFilterReq).isSatisfied()).isFalse();

            // After TenantResolutionFilter runs without a tenant (optional-tenant route):
            // @Nullable binds empty (satisfied, value absent); required stays unsatisfied
            var postFilterEmptyReq = HttpRequest.GET("/api/session");
            postFilterEmptyReq.setAttribute(TenantResolutionFilter.ATTR_FILTER_APPLIED, Boolean.TRUE);
            var nullableBound = binder.bind(nullCtx, postFilterEmptyReq);
            assertThat(nullableBound.isSatisfied()).isTrue();
            assertThat(nullableBound.isPresentAndSatisfied()).isFalse();
            assertThat(binder.bind(reqCtx, postFilterEmptyReq).isSatisfied()).isFalse();

            // When TenantContext is attached: binds present with the exact context
            var sampleCtx = new TenantContext(1L, ACME_SLUG, ACME_ORG_ID, "Acme", true, List.of());
            var postFilterPresentReq = HttpRequest.GET("/api/me");
            postFilterPresentReq.setAttribute(TenantResolutionFilter.ATTR_FILTER_APPLIED, Boolean.TRUE);
            postFilterPresentReq.setAttribute(TenantContext.REQUEST_ATTR, sampleCtx);
            var presentBound = binder.bind(reqCtx, postFilterPresentReq);
            assertThat(presentBound.isPresentAndSatisfied()).isTrue();
            assertThat(presentBound.getValue()).contains(sampleCtx);

            // -----------------------------------------------------------------
            // 2. OidcSessionRefreshService: admin demotion -> org removal -> 400 invalid_grant
            // -----------------------------------------------------------------
            Tenant acme = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(ACME_ORG_ID, ACME_SLUG, List.of("/workspace-admins")));
            Tenant globex = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(GLOBEX_ORG_ID, GLOBEX_SLUG, List.of("/members")));

            var aliceBrowser = new BrowserClient(port);
            assertThat(aliceBrowser.loginSession(
                    ALICE_SUB, "alice", "Alice Anderson",
                    List.of(OrgSpec.acmeAdmin(), OrgSpec.globexMember()),
                    "refresh-tok-1", System.currentTimeMillis()).statusCode()).isEqualTo(200);

            // Select acme -> alice is workspace admin (GET /admin returns 200)
            assertThat(aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(303);
            assertThat(aliceBrowser.get("/admin", Map.of(HttpHeaders.ACCEPT, "text/html")).statusCode()).isEqualTo(200);
            User aliceAcmeBefore = userRepo.findByTenantIdAndSubject(acme.id(), ALICE_SUB).orElseThrow();
            assertThat(aliceAcmeBefore.admin()).isTrue();

            // Also provision alice in globex via Bearer JWT so we can mint API keys & WS in both tenants
            String aliceGlobexJwt = keycloak.signJwt(ALICE_SUB, "alice", "alice@example.test",
                    "Alice Anderson", List.of(OrgSpec.globexMember()));
            assertThat(rawHttp.send(
                    java.net.http.HttpRequest.newBuilder(URI.create(baseUrl + "/api/me"))
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceGlobexJwt)
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            User aliceGlobex = userRepo.findByTenantIdAndSubject(globex.id(), ALICE_SUB).orElseThrow();

            // (A) Back-channel refresh demotes /workspace-admins in acme -> tenantAdmin flips to false!
            String demotedJwt = keycloak.signJwt(ALICE_SUB, "alice", "alice@example.test",
                    "Alice Anderson", List.of(OrgSpec.acmeMember(), OrgSpec.globexMember()));
            keycloak.setTokenHandler(body -> new TokenEndpointReply(200, tokenJson(jsonMapper, demotedJwt, "refresh-tok-2")));
            assertThat(aliceBrowser.get("/api/test-mt/force-refresh-due", Map.of()).statusCode()).isEqualTo(200);

            int beforeDemoteCalls = keycloak.tokenRequestCount();
            var adminAfterDemote = aliceBrowser.get("/admin", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(keycloak.tokenRequestCount()).isEqualTo(beforeDemoteCalls + 1);
            assertThat(adminAfterDemote.statusCode()).isEqualTo(403);

            var meAfterDemote = aliceBrowser.get("/api/me", Map.of());
            assertThat(meAfterDemote.statusCode()).isEqualTo(200);
            assertThat(meAfterDemote.body()).contains("\"workspaceAdmin\":false");
            assertThat(userRepo.findByTenantIdAndSubject(acme.id(), ALICE_SUB).orElseThrow().admin()).isFalse();

            // (B) Back-channel refresh removes acme org -> revokes acme API key & closes acme WS,
            //     while keeping globex API key & globex WS completely intact!
            String aliceAcmeKey = apiKeyService.create(aliceAcmeBefore, "acme-refresh-key", 7).rawToken();
            String aliceGlobexKey = apiKeyService.create(aliceGlobex, "globex-refresh-key", 7).rawToken();

            var acmeWsRec = new RecordingWs();
            var globexWsRec = new RecordingWs();
            WebSocket acmeWs = rawHttp.newWebSocketBuilder()
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceAcmeKey)
                    .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws?tenant=" + ACME_SLUG), acmeWsRec)
                    .get(5, TimeUnit.SECONDS);
            WebSocket globexWs = rawHttp.newWebSocketBuilder()
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceGlobexKey)
                    .header(HttpHeaders.ORIGIN, "http://127.0.0.1:" + port)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws?tenant=" + GLOBEX_SLUG), globexWsRec)
                    .get(5, TimeUnit.SECONDS);
            try {
                // Confirm both sockets are registered before triggering refresh
                acmeWs.sendText("{\"op\":\"ping\"}", true).join();
                assertThat(acmeWsRec.awaitContaining("\"pong\"")).isNotNull();
                globexWs.sendText("{\"op\":\"ping\"}", true).join();
                assertThat(globexWsRec.awaitContaining("\"pong\"")).isNotNull();

                String globexOnlyJwt = keycloak.signJwt(ALICE_SUB, "alice", "alice@example.test",
                        "Alice Anderson", List.of(OrgSpec.globexMember()));
                keycloak.setTokenHandler(body -> new TokenEndpointReply(200,
                        tokenJson(jsonMapper, globexOnlyJwt, "refresh-tok-3")));
                assertThat(aliceBrowser.get("/api/test-mt/force-refresh-due", Map.of()).statusCode()).isEqualTo(200);

                // Trigger refresh -> active acme dropped, auto-selects remaining globex!
                var meAfterDrop = aliceBrowser.get("/api/me", Map.of());
                assertThat(meAfterDrop.statusCode()).isEqualTo(200);
                assertThat(meAfterDrop.body()).contains("\"tenantSlug\":\"globex\"");

                // acme WS was disconnected with 1008 and acme API key was revoked (401)!
                assertThat(acmeWsRec.awaitCloseCode(5)).isEqualTo(1008);
                assertThat(rawHttp.send(
                        java.net.http.HttpRequest.newBuilder(URI.create(baseUrl + "/api/me"))
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceAcmeKey)
                                .GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);

                // globex API key and globex WS remain 100% healthy!
                assertThat(rawHttp.send(
                        java.net.http.HttpRequest.newBuilder(URI.create(baseUrl + "/api/me"))
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceGlobexKey)
                                .GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
                globexWs.sendText("{\"op\":\"ping\"}", true).join();
                assertThat(globexWsRec.awaitContaining("\"pong\"")).isNotNull();

                // (C) 400 invalid_grant invalidates browser session & disconnects open WS!
                keycloak.setTokenHandler(body -> new TokenEndpointReply(400,
                        "{\"error\":\"invalid_grant\",\"error_description\":\"Session not active\"}"));
                assertThat(aliceBrowser.get("/api/test-mt/force-refresh-due", Map.of()).statusCode()).isEqualTo(200);

                var expiredApiResp = aliceBrowser.get("/api/me", Map.of());
                assertThat(expiredApiResp.statusCode()).isEqualTo(401);
                assertThat(expiredApiResp.body()).contains("\"code\":\"session_expired\"");

                // Open WS for subject was also disconnected on session invalidation
                assertThat(globexWsRec.awaitCloseCode(5)).isEqualTo(1008);

                // Subsequent request with the invalidated session is unauthenticated (401) without calling Keycloak again
                int callsAfterInvalidation = keycloak.tokenRequestCount();
                var afterInvalidation = aliceBrowser.get("/api/me", Map.of());
                assertThat(afterInvalidation.statusCode()).isEqualTo(401);
                assertThat(keycloak.tokenRequestCount()).isEqualTo(callsAfterInvalidation);
            } finally {
                try { acmeWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
                try { globexWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join(); } catch (Exception ignored) {}
            }
        }
    }

    @Test
    void bearerJwtClientValidatorFallsBackToKeycloakClientIdWhenAcceptedClientsBlank() {
        String iss = "http://localhost:8081/realms/ichat-realm";
        var fallback = new BearerJwtClientValidator("   ", "custom-kc-client");
        assertThat(fallback.validate(new MapClaims(Map.of("iss", iss, "sub", "sub-1", "azp", "custom-kc-client")), null)).isTrue();
        assertThat(fallback.validate(new MapClaims(Map.of("iss", iss, "sub", "sub-1", "azp", "ichat-client")), null)).isFalse();

        var explicit = new BearerJwtClientValidator("cli-client, mobile-client", "custom-kc-client");
        assertThat(explicit.validate(new MapClaims(Map.of("iss", iss, "sub", "sub-1", "azp", "cli-client")), null)).isTrue();
        assertThat(explicit.validate(new MapClaims(Map.of("iss", iss, "sub", "sub-1", "azp", "custom-kc-client")), null)).isFalse();

        assertThatThrownBy(() -> new BearerJwtClientValidator("   ", "  "))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new BearerJwtClientValidator(",", "custom-kc-client"))
                .isInstanceOf(IllegalStateException.class);
    }

    private static String tokenJson(JsonMapper mapper, String jwt, String refreshToken) {
        try {
            return mapper.writeValueAsString(Map.of(
                    "access_token", jwt,
                    "id_token", jwt,
                    "refresh_token", refreshToken,
                    "expires_in", 300,
                    "token_type", "Bearer"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static long insertReturningId(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static long queryLong(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static String queryString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static void assertSqlState(Connection conn, String expectedSqlState, String sql) {
        assertThatThrownBy(() -> {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(sql);
            }
        }).isInstanceOf(SQLException.class)
                .satisfies(ex -> assertThat(((SQLException) ex).getSQLState()).isEqualTo(expectedSqlState));
    }
}
