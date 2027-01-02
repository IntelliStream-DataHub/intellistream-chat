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

import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.KeycloakRolesFinder;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.UnauthenticatedException;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.SavedMessageService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.AdminController;
import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.security.authentication.Authentication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies cold-restart persistence across PostgreSQL 18, on-disk Lucene index, and attachment
 * storage (the shared schema/index/file layout used across upgrades), Keycloak realm-migration
 * account linking, {@link CurrentUser} fast-path / fail-closed invariants, workspace-admin private
 * channel isolation, and {@code exposeUserEmails} enforcement.
 */
@Testcontainers
class UpgradeAndPrivacyBoundariesIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_upgrade")
            .withUsername("ichat")
            .withPassword("ichat");

    private Map<String, Object> baseProps(Path tempDir) {
        return Map.ofEntries(
                Map.entry("micronaut.server.port", -1),
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.enabled", false),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                Map.entry("ichat.search.async-indexing", false),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                Map.entry("ichat.link-previews.enabled", false),
                Map.entry("ichat.cleanup.enabled", false),
                Map.entry("ichat.moderation.purge-enabled", false),
                Map.entry("ichat.mail.scheduler-enabled", false),
                Map.entry("ichat.write-behind.enabled", false));
    }

    @Test
    void existingDatabaseAndLuceneIndexSurviveRestartWithAccountLinkingAndPrivacyEnforced(@TempDir Path tempDir)
            throws Exception {
        Long publicChannelId;
        Long privateChannelId;
        Long privateAttachmentId;
        Long dmConversationId;
        Long savedMsgId;
        Long aliceOriginalId;
        String aliceApiKey;
        String adminApiKey;

        // --- Phase 1: Seed workspace state (messages, reactions, pins, saves, attachments, DMs, Lucene) ---
        try (EmbeddedServer firstBoot = ApplicationContext.run(EmbeddedServer.class, baseProps(tempDir))) {
            var ctx = firstBoot.getApplicationContext();
            var userService = ctx.getBean(UserService.class);
            var channelService = ctx.getBean(ChannelService.class);
            var messageService = ctx.getBean(MessageService.class);
            var reactionService = ctx.getBean(ReactionService.class);
            var savedService = ctx.getBean(SavedMessageService.class);
            var attachmentService = ctx.getBean(AttachmentService.class);
            var conversationService = ctx.getBean(ConversationService.class);
            var apiKeyService = ctx.getBean(ApiKeyService.class);
            var index = ctx.getBean(MessageIndexService.class);

            long t = Tenant.DEFAULT_TENANT_ID;
            User alice = userService.upsert(t, new UserService.ClaimView(
                    "old-realm-sub-alice", "alice", "alice@example.test", true, "Alice Legacy", false));
            User bob = userService.upsert(t, new UserService.ClaimView(
                    "old-realm-sub-bob", "bob", "bob@example.test", true, "Bob Legacy", false));
            User admin = userService.upsert(t, new UserService.ClaimView(
                    "old-realm-sub-admin", "wsadmin", "admin@example.test", true, "Workspace Admin", true));
            // Default ichat.identity.link-by-verified-email=false must NOT relink a verified email
            User noRelink1 = userService.upsert(t, new UserService.ClaimView(
                    "norelink-sub-1", "norelink1", "norelink@example.test", true, "No Relink One", false));
            User noRelink2 = userService.upsert(t, new UserService.ClaimView(
                    "norelink-sub-2", "norelink2", "norelink@example.test", true, "No Relink Two", false));
            assertThat(noRelink2.id()).isNotEqualTo(noRelink1.id());

            // Two accounts sharing the same email to test ambiguous-email non-linking
            userService.upsert(t, new UserService.ClaimView(
                    "dup-sub-1", "dup1", "shared@example.test", true, "Dup One", false));
            userService.upsert(t, new UserService.ClaimView(
                    "dup-sub-2", "dup2", "shared@example.test", false, "Dup Two", false));

            aliceOriginalId = alice.id();

            var pub = channelService.create("General", "Public room", ChannelType.PUBLIC, alice, false);
            publicChannelId = pub.id();
            channelService.join(pub, bob);
            var priv = channelService.create("Top Secret", "Members only", ChannelType.PRIVATE, alice, false);
            privateChannelId = priv.id();

            var pubMsg = messageService.post(pub, alice, "Legacy public searchable xylophone");
            savedMsgId = pubMsg.id();
            reactionService.addReaction(pubMsg.id(), bob, "👍");
            messageService.pin(pubMsg.id(), alice);
            savedService.saveChannelMessage(pubMsg.id(), alice);

            var upload = attachmentService.upload(
                    priv, alice, "secret-plan.txt", "text/plain", 25, 1024 * 1024,
                    "Confidential quartzomega", new ByteArrayInputStream("top secret private bytes!".getBytes(StandardCharsets.UTF_8)));
            privateAttachmentId = upload.attachment().id();

            var dm = conversationService.directBetween(alice, bob);
            dmConversationId = dm.id();
            conversationService.post(dm, alice, "Legacy direct message sapphire");

            index.flushNow();

            aliceApiKey = apiKeyService.create(alice, "upgrade-alice", 7).rawToken();
            adminApiKey = apiKeyService.create(admin, "upgrade-admin", 7).rawToken();
        }

        // --- Phase 2: Cold restart on the SAME Postgres 19 DB + SAME Lucene/attachment dirs,
        //              with opt-in realm-migration verified-email relinking enabled ---
        var phase2Props = new java.util.HashMap<>(baseProps(tempDir));
        phase2Props.put("ichat.identity.link-by-verified-email", true);
        try (EmbeddedServer secondBoot = ApplicationContext.run(EmbeddedServer.class, phase2Props);
             HttpClient http = HttpClient.create(secondBoot.getURL())) {

            var ctx = secondBoot.getApplicationContext();
            var userService = ctx.getBean(UserService.class);
            var userRepo = ctx.getBean(UserRepository.class);
            var currentUser = ctx.getBean(CurrentUser.class);
            var appSettings = ctx.getBean(AppSettingsService.class);

            // 1. Pre-existing public search hit, reaction, pin, saved message, DM, and private attachment survived intact
            String aliceSearch = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/search?q=xylophone").bearerAuth(aliceApiKey), String.class);
            assertThat(aliceSearch).contains("Legacy public searchable xylophone");

            String pubMessages = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/channels/" + publicChannelId + "/messages").bearerAuth(aliceApiKey),
                    String.class);
            assertThat(pubMessages)
                    .contains("Legacy public searchable xylophone")
                    .contains("👍");

            String pubPins = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/channels/" + publicChannelId + "/pins").bearerAuth(aliceApiKey),
                    String.class);
            assertThat(pubPins).contains("\"" + savedMsgId + "\"");

            String alicePrivSearch = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/search?q=quartzomega").bearerAuth(aliceApiKey), String.class);
            assertThat(alicePrivSearch).contains("Confidential quartzomega");

            byte[] aliceDownload = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/attachments/" + privateAttachmentId + "/download").bearerAuth(aliceApiKey),
                    byte[].class);
            assertThat(new String(aliceDownload, StandardCharsets.UTF_8)).isEqualTo("top secret private bytes!");

            String aliceDm = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/conversations/" + dmConversationId + "/messages").bearerAuth(aliceApiKey),
                    String.class);
            assertThat(aliceDm).contains("Legacy direct message sapphire");

            String aliceSaved = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/saved").bearerAuth(aliceApiKey), String.class);
            assertThat(aliceSaved).contains("\"" + savedMsgId + "\"");

            // 2. Workspace admin NOT in private channel cannot read private messages, attachments, or search hits
            assertStatus(403, () -> http.toBlocking().exchange(
                    HttpRequest.GET("/api/channels/" + privateChannelId + "/messages").bearerAuth(adminApiKey),
                    String.class));
            assertStatus(403, () -> http.toBlocking().exchange(
                    HttpRequest.GET("/api/channels/" + privateChannelId + "/files").bearerAuth(adminApiKey),
                    String.class));
            assertStatus(403, () -> http.toBlocking().exchange(
                    HttpRequest.GET("/api/attachments/" + privateAttachmentId + "/download").bearerAuth(adminApiKey),
                    byte[].class));
            String adminSearch = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/search?q=quartzomega").bearerAuth(adminApiKey), String.class);
            assertThat(adminSearch).doesNotContain("Confidential quartzomega").doesNotContain("Top Secret");

            // 3. Public directory & hovercard profile NEVER expose emails even when exposeUserEmails=true,
            //    personal API keys are denied /admin (403), and the admin console masks emails when
            //    exposeUserEmails=false and reveals them when exposeUserEmails=true.
            assertStatus(403, () -> http.toBlocking().exchange(
                    HttpRequest.GET("/admin").bearerAuth(adminApiKey), String.class));

            long t = Tenant.DEFAULT_TENANT_ID;
            var adminTenant = new TenantContext(
                    t, Tenant.DEFAULT_SLUG, Tenant.DEFAULT_KEYCLOAK_ORG_ID, "Default Workspace", true, List.of());
            var memberTenant = new TenantContext(
                    t, Tenant.DEFAULT_SLUG, Tenant.DEFAULT_KEYCLOAK_ORG_ID, "Default Workspace", false, List.of());
            var adminController = ctx.getBean(AdminController.class);
            Authentication activeAdminAuth = Authentication.build(
                    "wsadmin",
                    List.of(KeycloakRolesFinder.ROLE_USER),
                    Map.of("sub", "old-realm-sub-admin",
                            "preferred_username", "wsadmin",
                            "email", "admin@example.test",
                            "email_verified", true,
                            "name", "Workspace Admin",
                            KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, Map.of(
                                    Tenant.DEFAULT_SLUG, Map.of(
                                            "id", Tenant.DEFAULT_KEYCLOAK_ORG_ID,
                                            "groups", List.of(KeycloakOrgClaimsParser.DEFAULT_ADMIN_GROUP)))));

            appSettings.setExposeUserEmails(t, false);
            assertThat(appSettings.current(t).exposeUserEmails()).isFalse();
            String dirHidden = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/users/directory?username=alice").bearerAuth(adminApiKey), String.class);
            assertThat(dirHidden).contains("\"username\":\"alice\"").doesNotContain("alice@example.test");
            String profileHidden = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/users/alice").bearerAuth(adminApiKey), String.class);
            assertThat(profileHidden).contains("\"username\":\"alice\"").doesNotContain("alice@example.test");
            String maskedAdminUsers = adminController.index(activeAdminAuth, adminTenant, HttpRequest.GET("/admin"))
                    .getModel().orElseThrow().get("userRows").toString();
            assertThat(maskedAdminUsers).doesNotContain("alice@example.test");

            appSettings.setExposeUserEmails(t, true);
            String profileStillHidden = http.toBlocking().retrieve(
                    HttpRequest.GET("/api/users/alice").bearerAuth(adminApiKey), String.class);
            assertThat(profileStillHidden).doesNotContain("alice@example.test");
            String exposedAdminUsers = adminController.index(activeAdminAuth, adminTenant, HttpRequest.GET("/admin"))
                    .getModel().orElseThrow().get("userRows").toString();
            assertThat(exposedAdminUsers).contains("alice@example.test");
            appSettings.setExposeUserEmails(t, false);

            // 4. Realm-migration verified-email account linking re-keys Alice's existing row
            User relinkedAlice = userService.upsert(t, new UserService.ClaimView(
                    "new-realm-sub-alice", "alice", "alice@example.test", true, "Alice Legacy", false));
            assertThat(relinkedAlice.id()).isEqualTo(aliceOriginalId);
            assertThat(relinkedAlice.subject()).isEqualTo("new-realm-sub-alice");

            // Unverified email NEVER links to Alice's existing row
            User unverifiedImpostor = userService.upsert(t, new UserService.ClaimView(
                    "unverified-sub-99", "impostor", "alice@example.test", false, "Impostor", false));
            assertThat(unverifiedImpostor.id()).isNotEqualTo(aliceOriginalId);

            // Ambiguous verified email shared by 2 accounts NEVER links to either
            User thirdShared = userService.upsert(t, new UserService.ClaimView(
                    "dup-sub-3", "dup3", "shared@example.test", true, "Dup Three", false));
            assertThat(userRepo.findByTenantIdAndEmailIgnoreCase(t, "shared@example.test")).hasSize(3);
            assertThat(thirdShared.subject()).isEqualTo("dup-sub-3");

            // 5. CurrentUser fast path: revoked tenant-admin claim must NOT serve stale admin=true row
            Authentication revokedAdminAuth = Authentication.build(
                    "wsadmin",
                    List.of(KeycloakRolesFinder.ROLE_USER),
                    Map.of("sub", "old-realm-sub-admin",
                            "preferred_username", "wsadmin",
                            "email", "admin@example.test",
                            "email_verified", true,
                            "name", "Workspace Admin",
                            KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, Map.of(
                                    Tenant.DEFAULT_SLUG, Map.of(
                                            "id", Tenant.DEFAULT_KEYCLOAK_ORG_ID,
                                            "groups", List.of("/members")))));
            User resolvedAdmin = currentUser.resolve(revokedAdminAuth, memberTenant);
            assertThat(resolvedAdmin.admin()).isFalse();

            // Missing immutable `sub` claim fails closed
            Authentication noSubAuth = Authentication.build(
                    "someone",
                    List.of(KeycloakRolesFinder.ROLE_USER),
                    Map.of("preferred_username", "someone",
                            KeycloakOrgClaimsParser.ORGANIZATION_CLAIM, Map.of(
                                    Tenant.DEFAULT_SLUG, Map.of(
                                            "id", Tenant.DEFAULT_KEYCLOAK_ORG_ID,
                                            "groups", List.of("/members")))));
            assertThatThrownBy(() -> currentUser.resolve(noSubAuth, memberTenant))
                    .isInstanceOf(UnauthenticatedException.class);
        }
    }

    private static void assertStatus(int expectedStatus, Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> assertThat(((HttpClientResponseException) ex).getStatus().getCode())
                        .isEqualTo(expectedStatus));
    }
}
