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
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.Poll;
import ai.intellistream.chat.domain.SecretAudience;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.BrowserClient;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.MockKeycloakServer;
import ai.intellistream.chat.multitenant.MultiTenantTestSupport.OrgSpec;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.secretshare.SecretCodec;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.SavedMessageService;
import ai.intellistream.chat.service.TenantService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpHeaders;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.runtime.server.EmbeddedServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ACME_ORG_ID;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ACME_SLUG;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.ALICE_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.BOB_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.CAROL_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.CLIENT_SECRET;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.DAVE_SUB;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.GLOBEX_ORG_ID;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.GLOBEX_SLUG;
import static ai.intellistream.chat.multitenant.MultiTenantTestSupport.OUTSIDER_SUB;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end multi-tenant HTTP, Admin, Search (Lucene), Branding, Secret Shares, API Key,
 * Workspace Switcher, and MCP isolation integration tests against real PostgreSQL 18, real Netty
 * {@link EmbeddedServer}, and RS256 Bearer JWTs verified via live JWKS.
 */
@Testcontainers
class MultiTenantHttpAndAdminIsolationIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_mt_http")
            .withUsername("ichat")
            .withPassword("ichat");

    /** Minimal valid 1x1 PNG bytes for custom tenant branding upload/serving verification. */
    private static final byte[] MINIMAL_PNG = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4,
            (byte) 0x89, 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, (byte) 0x9C, 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, (byte) 0xB4, 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, (byte) 0xAE,
            0x42, 0x60, (byte) 0x82
    };

    @Test
    void enforcesFullMultiTenantHttpAdminSearchBrandingSecretAndMcpIsolation(@TempDir Path tempDir)
            throws Exception {
        Path brandingDir = tempDir.resolve("branding");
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
                     Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                     Map.entry("ichat.search.async-indexing", false),
                     Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                     Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                     Map.entry("ichat.branding.dir", brandingDir.toString()),
                     Map.entry("ichat.link-previews.enabled", false),
                     Map.entry("ichat.cleanup.enabled", false),
                     Map.entry("ichat.moderation.purge-enabled", false),
                     Map.entry("ichat.mail.scheduler-enabled", false),
                     Map.entry("ichat.write-behind.enabled", false)))) {

            var ctx = server.getApplicationContext();
            var tenantService = ctx.getBean(TenantService.class);
            var userService = ctx.getBean(UserService.class);
            var userRepo = ctx.getBean(UserRepository.class);
            var channelService = ctx.getBean(ChannelService.class);
            var messageService = ctx.getBean(MessageService.class);
            var attachmentService = ctx.getBean(AttachmentService.class);
            var pollService = ctx.getBean(PollService.class);
            var savedService = ctx.getBean(SavedMessageService.class);
            var apiKeyService = ctx.getBean(ApiKeyService.class);
            var appSettings = ctx.getBean(AppSettingsService.class);
            var index = ctx.getBean(MessageIndexService.class);
            var suspensions = ctx.getBean(SuspensionRegistry.class);
            var jsonMapper = ctx.getBean(JsonMapper.class);

            int port = server.getPort();
            String baseUrl = "http://127.0.0.1:" + port;
            var rawHttp = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

            // -----------------------------------------------------------------
            // Seed two customer tenants (acme & globex) with colliding @alice
            // -----------------------------------------------------------------
            Tenant acme = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(ACME_ORG_ID, ACME_SLUG, List.of("/workspace-admins")));
            Tenant globex = tenantService.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(GLOBEX_ORG_ID, GLOBEX_SLUG, List.of("/workspace-admins")));
            assertThat(acme.id()).isNotEqualTo(globex.id());

            User aliceAcme = userService.upsert(acme.id(), new UserService.ClaimView(
                    ALICE_SUB, "alice", "alice@example.test", true, "Alice Anderson", true));
            User aliceGlobex = userService.upsert(globex.id(), new UserService.ClaimView(
                    ALICE_SUB, "alice", "alice@example.test", true, "Alice Anderson", false));
            assertThat(aliceAcme.id()).isNotEqualTo(aliceGlobex.id());
            assertThat(aliceAcme.username()).isEqualTo("alice");
            assertThat(aliceGlobex.username()).isEqualTo("alice");

            User bobAcme = userService.upsert(acme.id(), new UserService.ClaimView(
                    BOB_SUB, "bob", "bob@acme.example", true, "Bob Acme", false));
            User daveAcmeAdmin = userService.upsert(acme.id(), new UserService.ClaimView(
                    DAVE_SUB, "dave", "dave@acme.example", true, "Dave AcmeAdmin", true));
            User carolGlobex = userService.upsert(globex.id(), new UserService.ClaimView(
                    CAROL_SUB, "carol", "carol@globex.example", true, "Carol GlobexAdmin", true));

            // Seed channels, messages, threads, attachments, polls, saved items, and Lucene index
            Channel acmePublic = channelService.create("acme-public", "Acme public room", ChannelType.PUBLIC, aliceAcme, true);
            channelService.join(acmePublic, bobAcme);
            Channel acmePrivate = channelService.create("acme-private", "Acme secret room", ChannelType.PRIVATE, aliceAcme, true);
            Channel globexPublic = channelService.create("globex-public", "Globex public room", ChannelType.PUBLIC, carolGlobex, true);
            channelService.join(globexPublic, aliceGlobex);

            Message acmeParent = messageService.post(acmePublic, aliceAcme,
                    "Acme quarterly forecast zymurgy991 alpha");
            messageService.replyInThread(acmeParent.id(), bobAcme, "Acme thread reply zymurgy991");
            messageService.post(acmePrivate, aliceAcme, "Acme private vault secret772");
            Message globexMsg = messageService.post(globexPublic, carolGlobex,
                    "Globex roadmap hyperion884 beta");

            var acmeUpload = attachmentService.upload(
                    acmePublic, aliceAcme, "acme-plan.txt", "text/plain", 18, 1024 * 1024,
                    "Acme attachment zymurgy991",
                    new ByteArrayInputStream("acme-secret-bytes!".getBytes(StandardCharsets.UTF_8)));
            Long acmeAttachmentId = acmeUpload.attachment().id();

            Message pollHost = messageService.post(acmePublic, aliceAcme, "Acme lunch poll");
            Poll acmePoll = pollService.create(pollHost, "Acme lunch?", List.of("Tacos", "Ramen"));
            savedService.saveChannelMessage(acmeParent.id(), aliceAcme);

            index.flushNow();

            // Mint RS256 Bearer JWTs via MockKeycloakServer
            String outsiderJwt = keycloak.signJwt(OUTSIDER_SUB, "outsider", "outsider@example.test",
                    "Outsider Zero", List.of());
            String bobJwt = keycloak.signJwt(BOB_SUB, "bob", "bob@acme.example",
                    "Bob Acme", List.of(OrgSpec.acmeMember()));
            String aliceJwt = keycloak.signJwt(ALICE_SUB, "alice", "alice@example.test",
                    "Alice Anderson", List.of(OrgSpec.acmeAdmin(), OrgSpec.globexMember()));
            String carolJwt = keycloak.signJwt(CAROL_SUB, "carol", "carol@globex.example",
                    "Carol GlobexAdmin", List.of(OrgSpec.globexAdmin()));

            // -----------------------------------------------------------------
            // 1. 0-org fail-closed (outsider)
            // -----------------------------------------------------------------
            var outsiderBrowser = new BrowserClient(port);
            assertThat(outsiderBrowser.loginSession(OUTSIDER_SUB, "outsider", "Outsider Zero", List.of()).statusCode())
                    .isEqualTo(200);

            var outsiderChannelsHtml = outsiderBrowser.get("/channels", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(outsiderChannelsHtml.statusCode()).isEqualTo(303);
            assertThat(outsiderChannelsHtml.headers().firstValue(HttpHeaders.LOCATION)).contains("/no-workspace");

            var outsiderNoWsPage = outsiderBrowser.get("/no-workspace", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(outsiderNoWsPage.statusCode()).isEqualTo(200);

            var outsiderApi = outsiderBrowser.get("/api/channels", Map.of());
            assertThat(outsiderApi.statusCode()).isEqualTo(403);
            assertThat(outsiderApi.body()).contains("\"code\":\"no_organization\"");

            var outsiderMcpSession = outsiderBrowser.postJson("/mcp", mcpWhoamiPayload(), Map.of());
            assertThat(outsiderMcpSession.statusCode()).isEqualTo(403);
            assertThat(outsiderMcpSession.body()).contains("\"code\":\"no_organization\"");

            var outsiderSession = outsiderBrowser.get("/api/session", Map.of());
            assertThat(outsiderSession.statusCode()).isEqualTo(200);
            assertThat(outsiderSession.body())
                    .contains("\"authenticated\":true")
                    .contains("\"hasTenant\":false");

            // Bearer JWT with 0 orgs also fails closed on /api/channels and /mcp
            var outsiderJwtApi = bearerGet(rawHttp, baseUrl + "/api/channels", outsiderJwt, null);
            assertThat(outsiderJwtApi.statusCode()).isEqualTo(403);
            assertThat(outsiderJwtApi.body()).contains("\"code\":\"no_organization\"");

            var outsiderJwtMcp = bearerPostJson(rawHttp, baseUrl + "/mcp", outsiderJwt, null, mcpWhoamiPayload());
            assertThat(outsiderJwtMcp.statusCode()).isEqualTo(403);
            assertThat(outsiderJwtMcp.body()).contains("\"code\":\"no_organization\"");
            assertThat(userRepo.findAllBySubject(OUTSIDER_SUB)).isEmpty();

            // -----------------------------------------------------------------
            // 2. 1-org auto-select (bob in acme)
            // -----------------------------------------------------------------
            var bobChannels = bearerGet(rawHttp, baseUrl + "/api/channels", bobJwt, null);
            assertThat(bobChannels.statusCode()).isEqualTo(200);
            assertThat(bobChannels.body())
                    .contains("acme-public")
                    .doesNotContain("globex-public");

            var bobBrowser = new BrowserClient(port);
            assertThat(bobBrowser.loginSession(BOB_SUB, "bob", "Bob Acme", List.of(OrgSpec.acmeMember())).statusCode())
                    .isEqualTo(200);
            var bobBrowserChannels = bobBrowser.get("/api/channels", Map.of());
            assertThat(bobBrowserChannels.statusCode()).isEqualTo(200);
            assertThat(bobBrowserChannels.body()).contains("acme-public").doesNotContain("globex-public");

            // -----------------------------------------------------------------
            // 3. 2-org Bearer JWT (alice: acme admin + globex member)
            // -----------------------------------------------------------------
            var aliceNoTenant = bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, null);
            assertThat(aliceNoTenant.statusCode()).isEqualTo(400);
            assertThat(aliceNoTenant.body()).contains("\"code\":\"tenant_required\"");

            var aliceAcmeChannels = bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, ACME_SLUG);
            assertThat(aliceAcmeChannels.statusCode()).isEqualTo(200);
            assertThat(aliceAcmeChannels.body())
                    .contains("acme-public")
                    .doesNotContain("globex-public");
            var aliceAcmePrivSearch = bearerGet(rawHttp, baseUrl + "/api/channels/search?q=acme-private", aliceJwt, ACME_SLUG);
            assertThat(aliceAcmePrivSearch.statusCode()).isEqualTo(200);
            assertThat(aliceAcmePrivSearch.body()).contains("acme-private").doesNotContain("globex-public");

            var aliceGlobexChannels = bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, GLOBEX_SLUG);
            assertThat(aliceGlobexChannels.statusCode()).isEqualTo(200);
            assertThat(aliceGlobexChannels.body())
                    .contains("globex-public")
                    .doesNotContain("acme-public")
                    .doesNotContain("acme-private");

            var aliceOtherTenant = bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, "other");
            assertThat(aliceOtherTenant.statusCode()).isEqualTo(403);
            assertThat(aliceOtherTenant.body()).contains("\"code\":\"tenant_access_denied\"");

            // -----------------------------------------------------------------
            // 4. Browser session workspace switching & stale-tab guard (alice)
            // -----------------------------------------------------------------
            var aliceBrowser = new BrowserClient(port);
            assertThat(aliceBrowser.loginSession(ALICE_SUB, "alice", "Alice Anderson",
                    List.of(OrgSpec.acmeAdmin(), OrgSpec.globexMember())).statusCode()).isEqualTo(200);

            // Unselected 2-org session redirects HTML GET /channels -> 303 /workspaces
            var aliceUnselected = aliceBrowser.get("/channels", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(aliceUnselected.statusCode()).isEqualTo(303);
            assertThat(aliceUnselected.headers().firstValue(HttpHeaders.LOCATION)).contains("/workspaces");

            // GET /workspaces renders both acme and globex
            var workspacesPage = aliceBrowser.get("/workspaces", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(workspacesPage.statusCode()).isEqualTo(200);
            assertThat(workspacesPage.body()).contains(ACME_SLUG).contains(GLOBEX_SLUG);

            // POST /workspaces/switch rejects non-member slug with 403
            var badSwitch = aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", "other"), Map.of());
            assertThat(badSwitch.statusCode()).isEqualTo(403);

            // Switch to acme -> 303 /channels
            var switchAcme = aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", ACME_SLUG), Map.of());
            assertThat(switchAcme.statusCode()).isEqualTo(303);
            assertThat(switchAcme.headers().firstValue(HttpHeaders.LOCATION)).contains("/channels");
            var meInAcme = aliceBrowser.get("/api/me", Map.of());
            assertThat(meInAcme.statusCode()).isEqualTo(200);
            assertThat(meInAcme.body()).contains("\"tenantSlug\":\"acme\"").contains("\"workspaceAdmin\":true");

            // Switch to globex -> 303 /channels
            var switchGlobex = aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", GLOBEX_SLUG), Map.of());
            assertThat(switchGlobex.statusCode()).isEqualTo(303);
            assertThat(switchGlobex.headers().firstValue(HttpHeaders.LOCATION)).contains("/channels");
            var meInGlobex = aliceBrowser.get("/api/me", Map.of());
            assertThat(meInGlobex.statusCode()).isEqualTo(200);
            assertThat(meInGlobex.body()).contains("\"tenantSlug\":\"globex\"").contains("\"workspaceAdmin\":false");

            // Stale-tab X-Tenant: acme after switching to globex -> 409 tenant_switched
            var staleTabResp = aliceBrowser.get("/api/channels", Map.of("X-Tenant", ACME_SLUG));
            assertThat(staleTabResp.statusCode()).isEqualTo(409);
            assertThat(staleTabResp.body())
                    .contains("\"code\":\"tenant_switched\"")
                    .contains("\"activeTenant\":\"globex\"");

            // -----------------------------------------------------------------
            // 5. Personal API key pinning
            // -----------------------------------------------------------------
            String aliceAcmeKey = apiKeyService.create(aliceAcme, "acme-cli", 7).rawToken();
            String aliceGlobexKey = apiKeyService.create(aliceGlobex, "globex-cli", 7).rawToken();

            var keyAcmeOk = bearerGet(rawHttp, baseUrl + "/api/channels", aliceAcmeKey, null);
            assertThat(keyAcmeOk.statusCode()).isEqualTo(200);
            assertThat(keyAcmeOk.body()).contains("acme-public").doesNotContain("globex-public");

            var keyAcmeHeaderOk = bearerGet(rawHttp, baseUrl + "/api/channels", aliceAcmeKey, ACME_SLUG);
            assertThat(keyAcmeHeaderOk.statusCode()).isEqualTo(200);

            var keyMismatch = bearerGet(rawHttp, baseUrl + "/api/channels", aliceAcmeKey, GLOBEX_SLUG);
            assertThat(keyMismatch.statusCode()).isEqualTo(403);
            assertThat(keyMismatch.body()).contains("\"code\":\"tenant_mismatch\"");

            // API key minted by an acme workspace-admin is still denied /admin (403)
            var keyAdminDenied = bearerGet(rawHttp, baseUrl + "/admin", aliceAcmeKey, ACME_SLUG);
            assertThat(keyAdminDenied.statusCode()).isEqualTo(403);

            // -----------------------------------------------------------------
            // 6. Cross-tenant data & Lucene search isolation (from globex)
            //    Tested as BOTH globex-only carol AND same-sub alice in globex!
            // -----------------------------------------------------------------
            for (String globexToken : List.of(carolJwt, aliceGlobexKey)) {
                String hdr = globexToken.equals(carolJwt) ? GLOBEX_SLUG : null;

                // PUBLIC & PRIVATE channels of acme -> 404
                assertThat(bearerGet(rawHttp, baseUrl + "/api/channels/" + acmePublic.id() + "/messages",
                        globexToken, hdr).statusCode()).isEqualTo(404);
                assertThat(bearerGet(rawHttp, baseUrl + "/api/channels/" + acmePrivate.id() + "/messages",
                        globexToken, hdr).statusCode()).isEqualTo(404);

                // Thread of acme message -> 404
                assertThat(bearerGet(rawHttp, baseUrl + "/api/messages/" + acmeParent.id() + "/thread",
                        globexToken, hdr).statusCode()).isEqualTo(404);

                // Attachment download in acme -> 404
                assertThat(bearerGet(rawHttp, baseUrl + "/api/attachments/" + acmeAttachmentId + "/download",
                        globexToken, hdr).statusCode()).isEqualTo(404);

                // Poll in acme -> 404
                assertThat(bearerGet(rawHttp, baseUrl + "/api/polls/" + acmePoll.id(),
                        globexToken, hdr).statusCode()).isEqualTo(404);

                // Saved messages: zero acme saved messages even for colliding-sub alice, and cross-tenant save -> 404
                var savedResp = bearerGet(rawHttp, baseUrl + "/api/saved", globexToken, hdr);
                assertThat(savedResp.statusCode()).isEqualTo(200);
                assertThat(savedResp.body()).doesNotContain("zymurgy991").doesNotContain(String.valueOf(acmeParent.id()));

                var crossSaveReq = HttpRequest.newBuilder(
                                URI.create(baseUrl + "/api/saved/messages/" + acmeParent.id()))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + globexToken);
                if (hdr != null) crossSaveReq.header("X-Tenant", hdr);
                assertThat(rawHttp.send(crossSaveReq.PUT(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);

                // User directory -> shows globex users, NEVER bob (acme-only)
                var dirResp = bearerGet(rawHttp, baseUrl + "/api/users/directory?username=", globexToken, hdr);
                assertThat(dirResp.statusCode()).isEqualTo(200);
                assertThat(dirResp.body()).contains("\"username\":\"carol\"").doesNotContain("\"username\":\"bob\"");

                // @mention candidates in globex public channel -> NEVER leaks bob; acme channelId -> 404
                var mentionsGlobex = bearerGet(rawHttp,
                        baseUrl + "/api/mention-candidates?channelId=" + globexPublic.id() + "&q=",
                        globexToken, hdr);
                assertThat(mentionsGlobex.statusCode()).isEqualTo(200);
                assertThat(mentionsGlobex.body()).doesNotContain("\"username\":\"bob\"");

                var mentionsAcme = bearerGet(rawHttp,
                        baseUrl + "/api/mention-candidates?channelId=" + acmePublic.id() + "&q=",
                        globexToken, hdr);
                assertThat(mentionsAcme.statusCode()).isEqualTo(404);

                // Lucene /api/search -> zero cross-tenant hits for acme token, positive hit for globex token
                var searchAcmeTerm = bearerGet(rawHttp, baseUrl + "/api/search?q=zymurgy991", globexToken, hdr);
                assertThat(searchAcmeTerm.statusCode()).isEqualTo(200);
                assertThat(searchAcmeTerm.body()).doesNotContain("zymurgy991").doesNotContain("acme-public");

                var searchGlobexTerm = bearerGet(rawHttp, baseUrl + "/api/search?q=hyperion884", globexToken, hdr);
                assertThat(searchGlobexTerm.statusCode()).isEqualTo(200);
                assertThat(searchGlobexTerm.body()).contains("hyperion884").contains("globex-public");
            }
            // Positive control: acme search DOES find zymurgy991 and NEVER finds hyperion884
            var acmeSearchOwn = bearerGet(rawHttp, baseUrl + "/api/search?q=zymurgy991", aliceJwt, ACME_SLUG);
            assertThat(acmeSearchOwn.statusCode()).isEqualTo(200);
            assertThat(acmeSearchOwn.body()).contains("zymurgy991");
            var acmeSearchGlobex = bearerGet(rawHttp, baseUrl + "/api/search?q=hyperion884", aliceJwt, ACME_SLUG);
            assertThat(acmeSearchGlobex.statusCode()).isEqualTo(200);
            assertThat(acmeSearchGlobex.body()).doesNotContain("hyperion884");

            // -----------------------------------------------------------------
            // 7. Tenant-scoped /admin & per-tenant bans
            // -----------------------------------------------------------------
            // alice is currently active in globex (member only) -> GET /admin returns 403
            var aliceAdminInGlobex = aliceBrowser.get("/admin", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(aliceAdminInGlobex.statusCode()).isEqualTo(403);

            // Switch alice back to acme (workspace admin) -> GET /admin returns 200 with ONLY acme data
            assertThat(aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(303);
            var aliceAdminInAcme = aliceBrowser.get("/admin", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(aliceAdminInAcme.statusCode()).isEqualTo(200);
            assertThat(aliceAdminInAcme.body())
                    .contains("acme-public")
                    .contains("bob")
                    .doesNotContain("globex-public")
                    .doesNotContain("carol");

            // acme admin CANNOT delete/unarchive globex channel or ban/purge globex user -> 404
            assertThat(aliceBrowser.postForm("/admin/channels/" + globexPublic.id() + "/delete",
                    Map.of("name", globexPublic.name(), "expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(404);
            assertThat(aliceBrowser.postForm("/admin/channels/" + globexPublic.id() + "/unarchive",
                    Map.of("expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(404);
            assertThat(aliceBrowser.postForm("/admin/users/" + carolGlobex.id() + "/suspend",
                    Map.of("note", "cross-tenant", "expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(404);
            assertThat(aliceBrowser.postForm("/admin/users/" + carolGlobex.id() + "/messages/purge",
                    Map.of("expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(404);

            // Stale expectedTenant on admin POST is rejected without mutating settings
            String originalAcmeTitle = appSettings.current(acme.id()).title();
            var staleAdminJson = aliceBrowser.postForm("/admin/title",
                    Map.of("title", "Hijacked Title", "expectedTenant", GLOBEX_SLUG),
                    Map.of(HttpHeaders.ACCEPT, "application/json"));
            assertThat(staleAdminJson.statusCode()).isEqualTo(409);
            assertThat(staleAdminJson.body()).contains("\"code\":\"tenant_switched\"");
            assertThat(appSettings.current(acme.id()).title()).isEqualTo(originalAcmeTitle);

            var staleAdminHtml = aliceBrowser.postForm("/admin/title",
                    Map.of("title", "Hijacked Title HTML", "expectedTenant", GLOBEX_SLUG),
                    Map.of(HttpHeaders.ACCEPT, "text/html, */*;q=0.8"));
            assertThat(staleAdminHtml.statusCode()).isEqualTo(303);
            assertThat(staleAdminHtml.headers().firstValue(HttpHeaders.LOCATION)).contains("/admin");
            assertThat(appSettings.current(acme.id()).title()).isEqualTo(originalAcmeTitle);

            // Second acme admin (dave) bans alice in acme via HTTP POST /admin/users/{id}/suspend
            // (admins cannot be suspended until demoted from /workspace-admins in Keycloak first)
            var daveBrowser = new BrowserClient(port);
            assertThat(daveBrowser.loginSession(DAVE_SUB, "dave", "Dave AcmeAdmin",
                    List.of(OrgSpec.acmeAdmin())).statusCode()).isEqualTo(200);
            var daveAdminPage = daveBrowser.get("/admin", Map.of(HttpHeaders.ACCEPT, "text/html"));
            assertThat(daveAdminPage.statusCode()).isEqualTo(200);
            var daveAcme = userRepo.findByTenantIdAndSubject(acme.id(), DAVE_SUB).orElseThrow();
            assertThat(daveAdminPage.body())
                    .contains("/admin/users/" + aliceAcme.id() + "/revoke-credentials")
                    .doesNotContain("/admin/users/" + daveAcme.id() + "/revoke-credentials");

            assertThat(daveBrowser.postForm("/admin/users/" + aliceAcme.id() + "/suspend",
                    Map.of("note", "cannot ban admin", "expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(400);

            // Departing-admin credential revocation: dave CAN revoke an admin's acme API keys + WS
            // sessions without hitting the peer-admin suspend guard; alice's pre-revocation Bearer
            // JWT fails closed on POST /api/profile/api-keys (403), and her non-refreshable browser
            // session is immediately invalidated (401) so she must sign back in, while globex keys
            // stay valid and cross-tenant targets still return 404.
            assertThat(daveBrowser.postForm("/admin/users/" + carolGlobex.id() + "/revoke-credentials",
                    Map.of("note", "cross-tenant", "expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(404);
            assertThat(daveBrowser.postForm("/admin/users/" + aliceAcme.id() + "/revoke-credentials",
                    Map.of("note", "departing admin offboard", "expectedTenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(303);
            assertThat(bearerGet(rawHttp, baseUrl + "/api/channels", aliceAcmeKey, null).statusCode())
                    .isIn(401, 403);
            assertThat(bearerPostJson(rawHttp, baseUrl + "/api/profile/api-keys", aliceJwt, ACME_SLUG,
                    "{\"name\":\"jwt-blocked-after-revoke\",\"expiryDays\":30}").statusCode())
                    .isEqualTo(403);
            assertThat(aliceBrowser.postJson("/api/profile/api-keys",
                    "{\"name\":\"blocked-after-revoke\",\"expiryDays\":30}", Map.of()).statusCode())
                    .isEqualTo(401);
            assertThat(bearerGet(rawHttp, baseUrl + "/api/me", aliceGlobexKey, null).statusCode())
                    .isEqualTo(200);
            // Alice signs in fresh (post-revocation login) and selects acme for the suspend-in-acme test below
            assertThat(aliceBrowser.loginSession(ALICE_SUB, "alice", "Alice Anderson",
                    List.of(OrgSpec.acmeAdmin(), OrgSpec.globexMember()),
                    null, System.currentTimeMillis() + 1_000L).statusCode()).isEqualTo(200);
            assertThat(aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", ACME_SLUG), Map.of()).statusCode())
                    .isEqualTo(303);
            // Mint a fresh acme key for alice so the suspend test below also verifies ban-time revocation
            String aliceAcmeKeyForBan = apiKeyService.create(aliceAcme, "acme-pre-ban-key", 7).rawToken();
            assertThat(bearerGet(rawHttp, baseUrl + "/api/channels", aliceAcmeKeyForBan, null).statusCode())
                    .isEqualTo(200);

            // Demote alice in acme to member, then suspend alice in acme
            userService.upsert(acme.id(), new UserService.ClaimView(
                    ALICE_SUB, "alice", "alice@example.test", true, "Alice Anderson", false));
            var banAliceResp = daveBrowser.postForm("/admin/users/" + aliceAcme.id() + "/suspend",
                    Map.of("note", "policy test", "expectedTenant", ACME_SLUG), Map.of());
            assertThat(banAliceResp.statusCode()).isEqualTo(303);

            // alice is immediately blocked in acme (Bearer JWT + browser session + acme API key revoked)
            var aliceAcmeJwtBanned = bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, ACME_SLUG);
            assertThat(aliceAcmeJwtBanned.statusCode()).isEqualTo(403);
            assertThat(aliceAcmeJwtBanned.body()).contains("account_suspended");

            var aliceAcmeBrowserBanned = aliceBrowser.get("/api/channels", Map.of());
            assertThat(aliceAcmeBrowserBanned.statusCode()).isEqualTo(403);
            assertThat(aliceAcmeBrowserBanned.body()).contains("account_suspended");

            var aliceAcmeKeyAfterBan = bearerGet(rawHttp, baseUrl + "/api/channels", aliceAcmeKeyForBan, null);
            assertThat(aliceAcmeKeyAfterBan.statusCode()).isIn(401, 403);

            // MEANWHILE: alice remains 100% ACTIVE in globex (Bearer JWT, globex API key, AND browser switch!)
            var aliceGlobexJwtStillOk = bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, GLOBEX_SLUG);
            assertThat(aliceGlobexJwtStillOk.statusCode()).isEqualTo(200);
            assertThat(aliceGlobexJwtStillOk.body()).contains("globex-public");

            var aliceGlobexKeyStillOk = bearerGet(rawHttp, baseUrl + "/api/me", aliceGlobexKey, null);
            assertThat(aliceGlobexKeyStillOk.statusCode()).isEqualTo(200);
            assertThat(aliceGlobexKeyStillOk.body()).contains("\"tenantSlug\":\"globex\"");

            // Browser user banned in acme can still visit /workspaces and switch to globex!
            assertThat(aliceBrowser.get("/workspaces", Map.of(HttpHeaders.ACCEPT, "text/html")).statusCode())
                    .isEqualTo(200);
            assertThat(aliceBrowser.postForm("/workspaces/switch", Map.of("tenant", GLOBEX_SLUG), Map.of()).statusCode())
                    .isEqualTo(303);
            var aliceBrowserInGlobexOk = aliceBrowser.get("/api/channels", Map.of());
            assertThat(aliceBrowserInGlobexOk.statusCode()).isEqualTo(200);
            assertThat(aliceBrowserInGlobexOk.body()).contains("globex-public");

            // Unsuspend alice in acme for subsequent logo/secret/MCP checks
            assertThat(daveBrowser.postForm("/admin/users/" + aliceAcme.id() + "/unsuspend",
                    Map.of("expectedTenant", ACME_SLUG), Map.of()).statusCode()).isEqualTo(303);
            assertThat(suspensions.isSuspended(acme.id(), ALICE_SUB)).isFalse();
            assertThat(bearerGet(rawHttp, baseUrl + "/api/channels", aliceJwt, ACME_SLUG).statusCode()).isEqualTo(200);

            // -----------------------------------------------------------------
            // 8. Branding logo privacy (/branding/logo/acme?v=...)
            // -----------------------------------------------------------------
            Path acmeLogoRelDir = brandingDir.resolve(Long.toString(acme.id()));
            Files.createDirectories(acmeLogoRelDir);
            String logoFilename = "logo-acme-test.png";
            Files.write(acmeLogoRelDir.resolve(logoFilename), MINIMAL_PNG);
            String relLogoPath = AppSettingsService.tenantLogoRelativePath(acme.id(), logoFilename);
            appSettings.setLogoReturningPrevious(acme.id(), relLogoPath, "image/png");
            long logoVer = appSettings.current(acme.id()).logoVersion();
            assertThat(logoVer).isGreaterThan(0L);

            var aliceLogoResp = bearerGet(rawHttp, baseUrl + "/branding/logo/acme?v=" + logoVer, aliceJwt, ACME_SLUG);
            assertThat(aliceLogoResp.statusCode()).isEqualTo(200);
            assertThat(aliceLogoResp.headers().firstValue(HttpHeaders.CACHE_CONTROL).orElse(""))
                    .contains("private")
                    .doesNotContain("public");

            var carolLogoDenied = bearerGet(rawHttp, baseUrl + "/branding/logo/acme?v=" + logoVer, carolJwt, GLOBEX_SLUG);
            assertThat(carolLogoDenied.statusCode()).isEqualTo(403);
            assertThat(carolLogoDenied.headers().firstValue(HttpHeaders.CACHE_CONTROL).orElse(""))
                    .contains("private");

            var anonLogoDenied = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/branding/logo/acme?v=" + logoVer)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(anonLogoDenied.statusCode()).isEqualTo(403);

            // -----------------------------------------------------------------
            // 9. Secret shares isolation (SIGNED_IN secret in acme)
            // -----------------------------------------------------------------
            byte[] verifierBytes = new byte[SecretCodec.VERIFIER_BYTES];
            for (int i = 0; i < verifierBytes.length; i++) verifierBytes[i] = (byte) (i + 7);
            String verifier = SecretCodec.encode(verifierBytes);
            byte[] payloadBytes = new byte[SecretCodec.PAYLOAD_OVERHEAD + 16];
            payloadBytes[0] = SecretCodec.PAYLOAD_VERSION;
            for (int i = 1; i < payloadBytes.length; i++) payloadBytes[i] = (byte) (i * 3);
            String payload = SecretCodec.encode(payloadBytes);

            String createSecretJson = jsonMapper.writeValueAsString(Map.of(
                    "payload", payload,
                    "verifier", verifier,
                    "label", "Acme production token",
                    "lifetimeSeconds", 3600,
                    "audience", SecretAudience.SIGNED_IN.name()));
            var createdSecretResp = bearerPostJson(rawHttp, baseUrl + "/api/secrets", aliceJwt, ACME_SLUG, createSecretJson);
            assertThat(createdSecretResp.statusCode()).isEqualTo(201);
            String secretPublicId = jsonMapper.readValue(createdSecretResp.body(), JsonNode.class)
                    .get("publicId").getStringValue();
            String verifierJson = "{\"verifier\":\"" + verifier + "\"}";

            // carol (signed in to globex) CANNOT preview or open acme's SIGNED_IN secret
            var carolSecretStatus = bearerPostJson(rawHttp,
                    baseUrl + "/api/secrets/" + secretPublicId + "/status", carolJwt, GLOBEX_SLUG, verifierJson);
            assertThat(carolSecretStatus.statusCode()).isEqualTo(401);
            assertThat(carolSecretStatus.body()).contains("\"code\":\"sign_in_required\"");

            var carolSecretOpen = bearerPostJson(rawHttp,
                    baseUrl + "/api/secrets/" + secretPublicId + "/open", carolJwt, GLOBEX_SLUG, verifierJson);
            assertThat(carolSecretOpen.statusCode()).isEqualTo(401);
            assertThat(carolSecretOpen.body()).contains("\"code\":\"sign_in_required\"");

            // alice while active in globex ALSO cannot open acme's SIGNED_IN secret
            var aliceInGlobexOpen = bearerPostJson(rawHttp,
                    baseUrl + "/api/secrets/" + secretPublicId + "/open", aliceJwt, GLOBEX_SLUG, verifierJson);
            assertThat(aliceInGlobexOpen.statusCode()).isEqualTo(401);

            // alice in acme CAN open the secret and receives the exact payload
            var aliceInAcmeOpen = bearerPostJson(rawHttp,
                    baseUrl + "/api/secrets/" + secretPublicId + "/open", aliceJwt, ACME_SLUG, verifierJson);
            assertThat(aliceInAcmeOpen.statusCode()).isEqualTo(200);
            assertThat(aliceInAcmeOpen.body()).contains(payload);

            // -----------------------------------------------------------------
            // 10. MCP isolation (whoami + list_channels + get_channel_messages + search)
            // -----------------------------------------------------------------
            var mcpWhoamiAcme = bearerPostJson(rawHttp, baseUrl + "/mcp", aliceJwt, ACME_SLUG, mcpWhoamiPayload());
            assertThat(mcpWhoamiAcme.statusCode()).isEqualTo(200);
            assertThat(mcpWhoamiAcme.body())
                    .contains("tenantSlug")
                    .contains("acme")
                    .contains("tenantName")
                    .contains(acme.name());

            var mcpWhoamiGlobex = bearerPostJson(rawHttp, baseUrl + "/mcp", aliceJwt, GLOBEX_SLUG, mcpWhoamiPayload());
            assertThat(mcpWhoamiGlobex.statusCode()).isEqualTo(200);
            assertThat(mcpWhoamiGlobex.body())
                    .contains("globex")
                    .contains(globex.name());

            String listPublicChannelsRpc = """
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_channels","arguments":{"include_public":true}}}""";
            var mcpGlobexChannels = bearerPostJson(rawHttp, baseUrl + "/mcp", carolJwt, GLOBEX_SLUG, listPublicChannelsRpc);
            assertThat(mcpGlobexChannels.statusCode()).isEqualTo(200);
            assertThat(mcpGlobexChannels.body()).contains("globex-public").doesNotContain("acme-public");

            String crossTenantReadRpc = """
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_channel_messages","arguments":{"channel_id":"%s"}}}"""
                    .formatted(acmePublic.id());
            var mcpCrossRead = bearerPostJson(rawHttp, baseUrl + "/mcp", carolJwt, GLOBEX_SLUG, crossTenantReadRpc);
            assertThat(mcpCrossRead.statusCode()).isEqualTo(200);
            assertThat(mcpCrossRead.body()).contains("\"isError\":true").doesNotContain("zymurgy991");

            String crossTenantSearchRpc = """
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"search_messages","arguments":{"query":"zymurgy991"}}}""";
            var mcpCrossSearch = bearerPostJson(rawHttp, baseUrl + "/mcp", carolJwt, GLOBEX_SLUG, crossTenantSearchRpc);
            assertThat(mcpCrossSearch.statusCode()).isEqualTo(200);
            assertThat(mcpCrossSearch.body()).doesNotContain("zymurgy991");

            // Reverse direction: acme cannot read globex's message thread either (404)
            assertThat(bearerGet(rawHttp, baseUrl + "/api/messages/" + globexMsg.id() + "/thread",
                    aliceJwt, ACME_SLUG).statusCode()).isEqualTo(404);
        }
    }

    private static String mcpWhoamiPayload() {
        return """
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"whoami","arguments":{}}}""";
    }

    private static HttpResponse<String> bearerGet(HttpClient http,
                                                  String url,
                                                  String token,
                                                  String tenantHeader) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .GET();
        if (tenantHeader != null) {
            b.header("X-Tenant", tenantHeader);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> bearerPostJson(HttpClient http,
                                                       String url,
                                                       String token,
                                                       String tenantHeader,
                                                       String jsonBody) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(HttpHeaders.CONTENT_TYPE, "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (tenantHeader != null) {
            b.header("X-Tenant", tenantHeader);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
