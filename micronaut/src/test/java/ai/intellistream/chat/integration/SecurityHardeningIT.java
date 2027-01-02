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

import ai.intellistream.chat.domain.AdminAudit;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.mcp.McpToolDispatcher;
import ai.intellistream.chat.moderation.AuditService;
import ai.intellistream.chat.moderation.BanService;
import ai.intellistream.chat.repository.AdminAuditRepository;
import ai.intellistream.chat.repository.ApiKeyRepository;
import ai.intellistream.chat.repository.AppSettingsRepository;
import ai.intellistream.chat.repository.TenantRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.KeycloakOpenIdAuthenticationMapper;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.security.OidcSessionRefreshService;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import io.micronaut.security.authentication.Authentication;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.TenantService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.ws.WsClient;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.websocket.WebSocketSession;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PostgreSQL 19 integration regression tests for Wave B security hardening:
 * <ul>
 *   <li>{@link MessageService#delete}: departed/kicked author refused, cross-tenant ID refused,
 *       member delete in archived channel still allowed.</li>
 *   <li>{@link MessageService#replyInThread} &amp; {@link ConversationService#replyInThread}:
 *       non-member / cross-tenant reply to an existing thread-reply parent returns 403/404 (not 400).</li>
 *   <li>{@link UserService#upsert} verified-email relink (when enabled): revokes API keys,
 *       disconnects live WS sessions, and writes {@code user.identity.relink} audit row.</li>
 *   <li>{@link TenantService}: real PostgreSQL {@code uk_tenants_slug_lower} collision during
 *       relink &amp; slug rename recovers cleanly via JDBC savepoint and commits {@code app_settings};
 *       UUID-only relink refuses alias match.</li>
 *   <li>{@code MessageRestController} &amp; {@link McpToolDispatcher}: non-zero {@code replyCount}
 *       preserved on {@code MessageEvent.updated}.</li>
 * </ul>
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityHardeningIT implements TestPropertyProvider {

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
                "micronaut.server.port", "-1",
                "datasources.default.url", POSTGRES.getJdbcUrl(),
                "datasources.default.username", POSTGRES.getUsername(),
                "datasources.default.password", POSTGRES.getPassword(),
                "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm",
                "micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret",
                "ichat.write-behind.enabled", "false",
                "ichat.cleanup.enabled", "false",
                "ichat.link-previews.enabled", "false",
                "ichat.moderation.purge-enabled", "false"
        );
    }

    @Inject @Client("/") HttpClient http;
    @Inject UserService userService;
    @Inject UserRepository userRepository;
    @Inject ChannelService channelService;
    @Inject MessageService messageService;
    @Inject ConversationService conversationService;
    @Inject ApiKeyService apiKeyService;
    @Inject ApiKeyRepository apiKeyRepository;
    @Inject AuditService auditService;
    @Inject BanService banService;
    @Inject OidcSessionRefreshService oidcSessionRefresh;
    @Inject AdminAuditRepository auditRepository;
    @Inject TenantService tenantService;
    @Inject TenantRepository tenantRepository;
    @Inject AppSettingsRepository appSettingsRepository;
    @Inject JdbcOperations jdbc;
    @Inject SynchronousTransactionManager<Connection> txManager;
    @Inject WsHub wsHub;
    @Inject McpToolDispatcher mcpToolDispatcher;
    @Inject JsonMapper jsonMapper;

    @Test
    void messageDeleteEnforcesCurrentMembershipCrossTenantIsolationAndArchivedChannelDelete() {
        long t1 = Tenant.DEFAULT_TENANT_ID;
        Tenant t2 = tenantService.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("00000000-0000-0000-0000-000000000002", "other-org", List.of("/members")));

        User alice = userService.upsert(t1, new UserService.ClaimView(
                "sec-del-alice", "delalice", "delalice@example.test", true, "Alice", true));
        User bob = userService.upsert(t1, new UserService.ClaimView(
                "sec-del-bob", "delbob", "delbob@example.test", true, "Bob", false));
        User carolT2 = userService.upsert(t2.id(), new UserService.ClaimView(
                "sec-del-carol", "delcarol", "delcarol@example.test", true, "Carol", true));

        // 1. Departed author cannot delete own message after leaving channel
        var leftChan = channelService.create("del-left-chan", "Leave test", ChannelType.PUBLIC, alice, true);
        channelService.join(leftChan, bob);
        var bobLeftMsg = messageService.post(leftChan, bob, "Bob message before leaving");
        channelService.leave(leftChan, bob);

        assertThatThrownBy(() -> messageService.delete(bobLeftMsg.id(), bob))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(messageService.requireById(bobLeftMsg.id()).id()).isEqualTo(bobLeftMsg.id());

        // 2. Kicked author cannot delete own message after removal
        var kickChan = channelService.create("del-kick-chan", "Kick test", ChannelType.PUBLIC, alice, true);
        channelService.join(kickChan, bob);
        var bobKickedMsg = messageService.post(kickChan, bob, "Bob message before kick");
        channelService.removeMember(kickChan, bob, alice);

        assertThatThrownBy(() -> messageService.delete(bobKickedMsg.id(), bob))
                .isInstanceOf(AccessDeniedException.class);

        // 3. Cross-tenant user gets 404 (ResourceNotFoundException) and cannot lock or delete t1's message
        assertThatThrownBy(() -> messageService.delete(bobLeftMsg.id(), carolT2))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(messageService.requireById(bobLeftMsg.id()).id()).isEqualTo(bobLeftMsg.id());

        // 4. Current member CAN still delete own message in an archived channel
        var archivedChan = channelService.create("del-arch-chan", "Archive test", ChannelType.PUBLIC, alice, true);
        channelService.join(archivedChan, bob);
        var bobArchMsg = messageService.post(archivedChan, bob, "Bob message before archive");
        channelService.archive(archivedChan, alice, true);

        var deleted = messageService.delete(bobArchMsg.id(), bob);
        assertThat(deleted.id()).isEqualTo(bobArchMsg.id());
        assertThatThrownBy(() -> messageService.requireById(bobArchMsg.id()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void threadRepliesEnforceAccessBeforeDepthCheckInChannelsAndConversations() {
        long t1 = Tenant.DEFAULT_TENANT_ID;
        Tenant t2 = tenantService.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("00000000-0000-0000-0000-000000000003", "reply-other-org", List.of("/members")));

        User alice = userService.upsert(t1, new UserService.ClaimView(
                "sec-rep-alice", "repalice", "repalice@example.test", true, "Alice", true));
        User bob = userService.upsert(t1, new UserService.ClaimView(
                "sec-rep-bob", "repbob", "repbob@example.test", true, "Bob", false));
        User outsider = userService.upsert(t1, new UserService.ClaimView(
                "sec-rep-out", "repout", "repout@example.test", true, "Outsider", false));
        User carolT2 = userService.upsert(t2.id(), new UserService.ClaimView(
                "sec-rep-carol", "repcarol", "repcarol@example.test", true, "Carol", true));

        // Channel: PRIVATE room with root + reply1
        var privChan = channelService.create("sec-priv-thread", "Private", ChannelType.PRIVATE, alice, true);
        var rootMsg = messageService.post(privChan, alice, "Root message");
        var reply1 = messageService.replyInThread(rootMsg.id(), alice, "First thread reply");

        // Non-member replying to an existing thread-reply parent MUST get 403 (AccessDeniedException), NOT 400
        assertThatThrownBy(() -> messageService.replyInThread(reply1.id(), bob, "Oracle probe"))
                .isInstanceOf(AccessDeniedException.class);
        // Cross-tenant user MUST get 404 (ResourceNotFoundException), NOT 400
        assertThatThrownBy(() -> messageService.replyInThread(reply1.id(), carolT2, "Cross-tenant probe"))
                .isInstanceOf(ResourceNotFoundException.class);
        // Authorized member gets the depth error (IllegalArgumentException)
        assertThatThrownBy(() -> messageService.replyInThread(reply1.id(), alice, "Nested reply"))
                .isInstanceOf(IllegalArgumentException.class);

        // Conversation (DM between alice and bob): root + dmReply1
        var dm = conversationService.directBetween(alice, bob);
        var dmRoot = conversationService.post(dm, alice, "DM root");
        var dmReply1 = conversationService.replyInThread(dmRoot.id(), bob, "DM reply");

        // Same-tenant non-member MUST get 403 (AccessDeniedException), NOT 400
        assertThatThrownBy(() -> conversationService.replyInThread(dmReply1.id(), outsider, "DM oracle probe"))
                .isInstanceOf(AccessDeniedException.class);
        // Cross-tenant user MUST get 404 (ResourceNotFoundException), NOT 400
        assertThatThrownBy(() -> conversationService.replyInThread(dmReply1.id(), carolT2, "DM cross-tenant probe"))
                .isInstanceOf(ResourceNotFoundException.class);
        // Participant gets the depth error (IllegalArgumentException)
        assertThatThrownBy(() -> conversationService.replyInThread(dmReply1.id(), alice, "Nested DM reply"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verifiedEmailRelinkRevokesApiKeysDisconnectsWebSocketAndWritesAudit() {
        long t = Tenant.DEFAULT_TENANT_ID;
        var optInUserService = new UserService(
                userRepository, txManager, null, apiKeyRepository, wsHub, auditService, oidcSessionRefresh, true);

        User original = optInUserService.upsert(t, new UserService.ClaimView(
                "relink-old-sub", "relinkuser", "relink-audit@example.test", true, "Relink User", false));

        String rawApiKey = apiKeyService.create(original, "pre-relink-key", 7).rawToken();
        assertThat(apiKeyService.verify(rawApiKey)).isInstanceOf(ApiKeyService.VerifyResult.Valid.class);

        WebSocketSession wsSession = mock(WebSocketSession.class);
        when(wsSession.getId()).thenReturn("ws-relink-" + original.id());
        when(wsSession.isOpen()).thenReturn(true);
        var wsClient = new WsClient(wsSession, null, t, Tenant.DEFAULT_SLUG, original, Instant.now());
        wsHub.register(wsClient);
        assertThat(wsHub.findBySessionId(wsClient.sessionId())).isNotNull();

        Authentication staleOldAuth = Authentication.build("relinkuser", List.of("ROLE_USER"), Map.of(
                "sub", "relink-old-sub",
                KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT, System.currentTimeMillis() - 1_000L));

        User relinked = optInUserService.upsert(t, new UserService.ClaimView(
                "relink-new-sub", "relinkuser", "relink-audit@example.test", true, "Relink User", false));

        assertThat(relinked.id()).isEqualTo(original.id());
        assertThat(relinked.subject()).isEqualTo("relink-new-sub");

        // 1. Personal API key issued under previous subject is immediately revoked
        assertThat(apiKeyService.verify(rawApiKey)).isNotInstanceOf(ApiKeyService.VerifyResult.Valid.class);

        // 2. Live WebSocket session is disconnected with dedicated 1008 identity_relinked reason (NOT SUSPENDED_CLOSE)
        assertThat(WsHub.IDENTITY_RELINKED_CLOSE.getCode()).isEqualTo(1008);
        assertThat(WsHub.IDENTITY_RELINKED_CLOSE.getReason()).isEqualTo("identity_relinked");
        verify(wsSession).close(WsHub.IDENTITY_RELINKED_CLOSE);
        assertThat(wsHub.findBySessionId(wsClient.sessionId())).isNull();

        // 3. Previous subject is marked superseded & its browser sessions invalidated: a stale token
        //    carrying `relink-old-sub` CANNOT reverse-relink the original row back from `relink-new-sub`.
        assertThat(oidcSessionRefresh.isForcedRevalidationPending(staleOldAuth)).isTrue();
        User staleProbe = optInUserService.upsert(t, new UserService.ClaimView(
                "relink-old-sub", "relinkuser", "relink-audit@example.test", true, "Relink User", false));
        assertThat(staleProbe.id()).isNotEqualTo(original.id());
        assertThat(userRepository.findById(original.id()).orElseThrow().subject()).isEqualTo("relink-new-sub");

        // 4. AdminAudit record `user.identity.relink` persisted for target user
        var audits = auditRepository.findByTargetUserPaged(t, original.id(), 10, 0);
        assertThat(audits).anySatisfy(row -> {
            assertThat(row.action()).isEqualTo("user.identity.relink");
            assertThat(row.targetRef()).isEqualTo("subject:relink-old-sub");
            assertThat(row.detail()).contains("relink-old-sub").contains("relink-new-sub");
        });
    }

    @Test
    void banServiceRevokeCredentialsHandlesDepartingAdminWhilePreservingPeerAdminProtection() {
        long t1 = Tenant.DEFAULT_TENANT_ID;
        Tenant t2 = tenantService.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("00000000-0000-0000-0000-000000000009", "ban-other-org", List.of("/members")));

        User activeAdmin = userService.upsert(t1, new UserService.ClaimView(
                "ban-active-admin", "banactive", "banactive@example.test", true, "Active Admin", true));
        User departingAdmin = userService.upsert(t1, new UserService.ClaimView(
                "ban-departing-admin", "bandepart", "bandepart@example.test", true, "Departing Admin", true));
        User departingAdminInT2 = userService.upsert(t2.id(), new UserService.ClaimView(
                "ban-departing-admin", "bandepart", "bandepart@example.test", true, "Departing Admin", true));

        // 1. Peer-admin protection remains intact: activeAdmin still cannot suspend departingAdmin while admin=true
        assertThatThrownBy(() -> banService.suspend(activeAdmin, departingAdmin, "offboarded"))
                .isInstanceOf(PublicBadRequestException.class);
        // Self credential revoke is refused
        assertThatThrownBy(() -> banService.revokeCredentials(activeAdmin, activeAdmin, "self"))
                .isInstanceOf(PublicBadRequestException.class);
        // Cross-tenant target is refused with 404
        assertThatThrownBy(() -> banService.revokeCredentials(activeAdmin, departingAdminInT2, "cross-tenant"))
                .isInstanceOf(ResourceNotFoundException.class);

        // 2. Departing admin holds personal API keys in BOTH t1 and t2 + a live WS session in t1
        String t1ApiKey = apiKeyService.create(departingAdmin, "departing-t1-key", 7).rawToken();
        String t2ApiKey = apiKeyService.create(departingAdminInT2, "departing-t2-key", 7).rawToken();
        assertThat(apiKeyService.verify(t1ApiKey)).isInstanceOf(ApiKeyService.VerifyResult.Valid.class);
        assertThat(apiKeyService.verify(t2ApiKey)).isInstanceOf(ApiKeyService.VerifyResult.Valid.class);

        WebSocketSession wsSession = mock(WebSocketSession.class);
        when(wsSession.getId()).thenReturn("ws-depart-" + departingAdmin.id());
        when(wsSession.isOpen()).thenReturn(true);
        var wsClient = new WsClient(wsSession, null, t1, Tenant.DEFAULT_SLUG, departingAdmin, Instant.now());
        wsHub.register(wsClient);

        // 3. revokeCredentials succeeds even while departingAdmin.admin() == true:
        //    marks forced OIDC revalidation, revokes t1 API key, keeps t2 API key valid, closes WS with 1008 token_expired, and audits
        Authentication cachedDepartAuth = Authentication.build("bandepart", List.of("ROLE_USER"), Map.of(
                "sub", departingAdmin.subject(),
                KeycloakOpenIdAuthenticationMapper.ATTR_LAST_ORG_REFRESH_AT, System.currentTimeMillis() - 1_000L));
        var res = banService.revokeCredentials(activeAdmin, departingAdmin, "removed from org in Keycloak");
        assertThat(res.summary()).contains("1 API key(s)").contains("1 live session(s)");
        assertThat(oidcSessionRefresh.isForcedRevalidationPending(cachedDepartAuth)).isTrue();
        assertThat(apiKeyService.verify(t1ApiKey)).isNotInstanceOf(ApiKeyService.VerifyResult.Valid.class);
        assertThat(apiKeyService.verify(t2ApiKey)).isInstanceOf(ApiKeyService.VerifyResult.Valid.class);
        verify(wsSession).close(WsHub.TOKEN_EXPIRED_CLOSE);
        assertThat(wsHub.findBySessionId(wsClient.sessionId())).isNull();

        var audits = auditRepository.findByTargetUserPaged(t1, departingAdmin.id(), 10, 0);
        assertThat(audits).anySatisfy(row -> {
            assertThat(row.action()).isEqualTo(AdminAudit.REVOKE_CREDENTIALS);
            assertThat(row.actorId()).isEqualTo(activeAdmin.id());
            assertThat(row.detail()).contains("revoked 1 API key(s)").contains("removed from org in Keycloak");
        });
    }

    @Test
    void tenantServiceSavepointRecoversFromSlugCollisionOnRelinkAndRenameAndRequiresUuidOnly() {
        // 1. UUID-only relink: configuring default-org-id to a mutable alias MUST NOT relink default tenant #1
        String aliasConfigured = "alias-only-org";
        var aliasSvc = new TenantService(
                tenantRepository, appSettingsRepository, jdbc, txManager, aliasConfigured, 60L);
        var aliasOrg = aliasSvc.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("11111111-1111-1111-1111-111111111111", aliasConfigured, List.of("/members")));
        assertThat(aliasOrg.id()).isNotEqualTo(Tenant.DEFAULT_TENANT_ID);
        assertThat(tenantRepository.findById(Tenant.DEFAULT_TENANT_ID).orElseThrow().keycloakOrgId())
                .isEqualTo(Tenant.DEFAULT_KEYCLOAK_ORG_ID);

        // 2. Real PostgreSQL uk_tenants_slug_lower collision during slug rename:
        //    Seed holder ("taken-rename-slug") and mover ("mover-initial-slug"). Use a spy repository
        //    whose findBySlugIgnoreCase hides the collision once to simulate a concurrent race, forcing
        //    the real UPDATE to hit Postgres SQLSTATE 23505 -> JDBC savepoint rollback -> clean tx commit!
        var holder = tenantService.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("22222222-2222-2222-2222-222222222222", "taken-rename-slug", List.of("/members")));
        var mover = tenantService.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("33333333-3333-3333-3333-333333333333", "mover-initial-slug", List.of("/members")));
        assertThat(holder.slug()).isEqualTo("taken-rename-slug");

        // Delete mover's app_settings first so its re-insert after the colliding UPDATE proves
        // the JDBC savepoint cleared PostgreSQL's 25P02 aborted transaction state cleanly.
        appSettingsRepository.deleteById(mover.id());
        assertThat(appSettingsRepository.findById(mover.id())).isEmpty();

        TenantRepository racingRenameRepo = spy(tenantRepository);
        AtomicBoolean hideRenameOnce = new AtomicBoolean(true);
        when(racingRenameRepo.findBySlugIgnoreCase("taken-rename-slug")).thenAnswer(inv -> {
            if (hideRenameOnce.compareAndSet(true, false)) {
                return Optional.empty();
            }
            return tenantRepository.findBySlugIgnoreCase("taken-rename-slug");
        });
        var racingRenameSvc = new TenantService(
                racingRenameRepo, appSettingsRepository, jdbc, txManager, Tenant.DEFAULT_KEYCLOAK_ORG_ID, 60L);
        var afterRenameRace = racingRenameSvc.ensureFromKeycloakOrg(
                new KeycloakOrgMembership(mover.keycloakOrgId(), "taken-rename-slug", List.of("/members")));
        // Spy actually hid the holder (so the UPDATE ran and hit 23505), savepoint rolled it back,
        // mover kept its existing slug, and app_settings re-inserted cleanly inside the same tx!
        assertThat(hideRenameOnce.get()).isFalse();
        assertThat(afterRenameRace.id()).isEqualTo(mover.id());
        assertThat(afterRenameRace.slug()).isEqualTo("mover-initial-slug");
        assertThat(appSettingsRepository.findById(mover.id())).isPresent();

        // 3. Real PostgreSQL uk_tenants_slug_lower collision during default-tenant relink:
        //    Restore/verify default tenant #1 is unlinked, seed another tenant holding "relink-taken-slug",
        //    simulate race by hiding "relink-taken-slug" on probe, and prove JDBC savepoint recovers
        //    from 23505 (no 25P02 aborted tx), relinks #1 keeping its existing slug, and commits app_settings!
        var relinkBlocker = tenantService.ensureFromKeycloakOrg(
                new KeycloakOrgMembership("44444444-4444-4444-4444-444444444444", "relink-taken-slug", List.of("/members")));
        assertThat(relinkBlocker.slug()).isEqualTo("relink-taken-slug");

        String targetUuid = "55555555-5555-5555-5555-555555555555";
        TenantRepository racingRelinkRepo = spy(tenantRepository);
        AtomicBoolean hideRelinkOnce = new AtomicBoolean(true);
        when(racingRelinkRepo.findBySlugIgnoreCase("relink-taken-slug")).thenAnswer(inv -> {
            if (hideRelinkOnce.compareAndSet(true, false)) {
                return Optional.empty();
            }
            return tenantRepository.findBySlugIgnoreCase("relink-taken-slug");
        });

        try {
            appSettingsRepository.deleteById(Tenant.DEFAULT_TENANT_ID);
            assertThat(appSettingsRepository.findById(Tenant.DEFAULT_TENANT_ID)).isEmpty();
            var relinkSvc = new TenantService(
                    racingRelinkRepo, appSettingsRepository, jdbc, txManager, targetUuid, 60L);
            var relinkedDefault = relinkSvc.ensureFromKeycloakOrg(
                    new KeycloakOrgMembership(targetUuid, "relink-taken-slug", List.of("/members")));
            assertThat(hideRelinkOnce.get()).isFalse();
            assertThat(relinkedDefault.id()).isEqualTo(Tenant.DEFAULT_TENANT_ID);
            assertThat(relinkedDefault.keycloakOrgId()).isEqualTo(targetUuid);
            assertThat(relinkedDefault.slug()).isEqualTo(Tenant.DEFAULT_SLUG);
            assertThat(appSettingsRepository.findById(Tenant.DEFAULT_TENANT_ID)).isPresent();
        } finally {
            // Restore seeded default tenant #1 so other tests in this class see clean state
            txManager.executeWrite(status -> jdbc.prepareStatement(
                    "UPDATE tenants SET keycloak_org_id = ?, slug = ?, name = ? WHERE id = ?",
                    ps -> {
                        ps.setString(1, Tenant.DEFAULT_KEYCLOAK_ORG_ID);
                        ps.setString(2, Tenant.DEFAULT_SLUG);
                        ps.setString(3, "Default Workspace");
                        ps.setLong(4, Tenant.DEFAULT_TENANT_ID);
                        return ps.executeUpdate();
                    }));
            tenantService.clearCache();
        }
    }

    @Test
    void messageEditReactionAndMcpAddReactionBroadcastNonZeroReplyCountOnMessageEventUpdated() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        User alice = userService.upsert(t, new UserService.ClaimView(
                "sec-rc-alice", "rcalice", "rcalice@example.test", true, "RC Alice", true));
        String aliceApiKey = apiKeyService.create(alice, "rc-key", 7).rawToken();

        var chan = channelService.create("reply-count-chan", "Reply count broadcast", ChannelType.PUBLIC, alice, true);
        var root = messageService.post(chan, alice, "Thread parent message");
        messageService.replyInThread(root.id(), alice, "Reply one");
        messageService.replyInThread(root.id(), alice, "Reply two");

        List<String> frames = new ArrayList<>();
        WebSocketSession subSession = mock(WebSocketSession.class);
        when(subSession.getId()).thenReturn("ws-rc-sub");
        when(subSession.isOpen()).thenReturn(true);
        when(subSession.sendAsync(anyString())).thenAnswer(inv -> {
            frames.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(inv.getArgument(0));
        });
        var subClient = new WsClient(subSession, null, t, Tenant.DEFAULT_SLUG, alice, Instant.now());
        wsHub.register(subClient);
        wsHub.subscribe(subClient, "c1", "/topic/channels/" + chan.id());
        try {
            // 1. MessageRestController PATCH /api/messages/{id} -> MessageEvent.updated has replyCount: 2
            frames.clear();
            var editResp = http.toBlocking().exchange(
                    HttpRequest.PATCH("/api/messages/" + root.id(), "{\"body\":\"Thread parent edited\"}")
                            .contentType(MediaType.APPLICATION_JSON_TYPE)
                            .bearerAuth(aliceApiKey),
                    String.class);
            assertThat(editResp.code()).isEqualTo(200);
            assertThat(frames).anySatisfy(frame ->
                    assertThat(frame).contains("\"type\":\"updated\"").contains("\"replyCount\":2"));

            // 2. MessageRestController POST /api/messages/{id}/reactions -> MessageEvent.updated has replyCount: 2
            frames.clear();
            var reactResp = http.toBlocking().exchange(
                    HttpRequest.POST("/api/messages/" + root.id() + "/reactions", "{\"emoji\":\"🔥\"}")
                            .contentType(MediaType.APPLICATION_JSON_TYPE)
                            .bearerAuth(aliceApiKey),
                    String.class);
            assertThat(reactResp.code()).isEqualTo(200);
            assertThat(frames).anySatisfy(frame ->
                    assertThat(frame).contains("\"type\":\"updated\"").contains("\"replyCount\":2"));

            // 3. McpToolDispatcher add_reaction -> MessageEvent.updated has replyCount: 2
            frames.clear();
            var tenantCtx = new TenantContext(
                    t, Tenant.DEFAULT_SLUG, Tenant.DEFAULT_KEYCLOAK_ORG_ID, "Default Workspace", true, List.of());
            JsonNode args = jsonMapper.readValue(
                    "{\"message_id\":" + root.id() + ",\"emoji\":\"🚀\"}", JsonNode.class);
            mcpToolDispatcher.call(alice, tenantCtx, "add_reaction", args);
            assertThat(frames).anySatisfy(frame ->
                    assertThat(frame).contains("\"type\":\"updated\"").contains("\"replyCount\":2"));
        } finally {
            wsHub.unregister(subClient);
        }
    }
}
