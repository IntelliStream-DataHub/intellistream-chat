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

import ai.intellistream.chat.domain.AdminAudit;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ApiKeyRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.TxCallbacks;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.time.Instant;
import java.util.Objects;

/**
 * Per-tenant account suspension and restoration with immediate in-memory {@link SuspensionRegistry}
 * enforcement, tenant-scoped WebSocket session eviction, tenant-scoped API-key revocation, and
 * auditing.
 *
 * <p><strong>Multi-tenant Keycloak boundary:</strong> In a shared Keycloak realm where one person
 * can belong to multiple customer organizations, suspending an account in Tenant A MUST NEVER
 * call realm-wide {@code KeycloakAdminClient.disableAndLogout(subject)} / {@code setEnabled},
 * which would lock the user out of unrelated customer workspaces. Tenant bans are therefore
 * enforced strictly locally per {@code (tenantId, userId)}.
 *
 * <p><strong>Departing-admin invariant:</strong> {@code users.admin} is a cached snapshot of the
 * target user's Keycloak organization admin group, refreshed when that user next authenticates or
 * refreshes their OIDC session. Removing a departing admin from the organization in Keycloak
 * immediately cuts off future workspace access (and revokes API keys / WebSockets on session
 * refresh); to also suspend their local row here, their cached {@code users.admin} flag must no
 * longer be {@code true}.
 */
@Singleton
public class BanService {

    private static final Logger log = LoggerFactory.getLogger(BanService.class);
    private static final int MAX_NOTE = 500;
    private static final int MAX_DETAIL = 1000;

    private final UserRepository users;
    private final AuditService audit;
    private final SuspensionRegistry suspensions;
    private final WsHub wsHub;
    private final @Nullable ApiKeyRepository apiKeys;
    private final SynchronousTransactionManager<Connection> txManager;

    public BanService(UserRepository users,
                      AuditService audit,
                      SuspensionRegistry suspensions,
                      WsHub wsHub,
                      @Nullable ApiKeyRepository apiKeys,
                      SynchronousTransactionManager<Connection> txManager) {
        this.users = users;
        this.audit = audit;
        this.suspensions = suspensions;
        this.wsHub = wsHub;
        this.apiKeys = apiKeys;
        this.txManager = txManager;
    }

    public Result suspend(User admin, User target, @Nullable String note) {
        Objects.requireNonNull(admin, "admin");
        Objects.requireNonNull(target, "target");
        String[] auditDetailHolder = new String[1];
        Result result = txManager.executeWrite(status -> {
            var managed = loadInTenant(admin.tenantId(), target);
            if (Objects.equals(admin.id(), managed.id())) {
                throw new PublicBadRequestException("You cannot suspend your own account.");
            }
            if (managed.admin()) {
                throw new PublicBadRequestException(
                        "Administrators cannot be suspended here — remove their workspace admin group in Keycloak first.");
            }
            if (managed.isSuspended()) {
                return new Result(managed, managed.username() + " is already suspended.");
            }

            long tenantId = managed.tenantId();
            long userId = managed.id();
            String subject = managed.subject();

            // Registry before DB write so there is no gap; undo on rollback.
            TxCallbacks.afterRollback(status, () -> suspensions.unsuspend(tenantId, userId, subject));
            suspensions.suspend(tenantId, userId, subject);

            Instant now = Instant.now();
            String truncatedNote = truncate(note);
            users.updateSuspension(userId, now, truncatedNote, admin.id());

            if (apiKeys != null) {
                apiKeys.revokeAllForTenantUser(tenantId, userId, now);
            }

            wsHub.disconnectUser(userId);
            var updated = users.findByIdAndTenantId(userId, tenantId).orElse(managed);

            log.info("Account suspended in tenant {}: {} by {}", tenantId, updated.username(), admin.username());
            auditDetailHolder[0] = detail("suspended in workspace; live sessions closed"
                    + (truncatedNote == null ? "" : "; note: " + truncatedNote));
            var summary = updated.username() + " suspended in this workspace; live sessions closed.";
            return new Result(updated, summary);
        });
        if (auditDetailHolder[0] != null) {
            audit.recordOnUser(admin, AdminAudit.SUSPEND, result.user(), auditDetailHolder[0]);
        }
        return result;
    }

    public Result unsuspend(User admin, User target) {
        Objects.requireNonNull(admin, "admin");
        Objects.requireNonNull(target, "target");
        boolean[] unsuspended = new boolean[1];
        Result result = txManager.executeWrite(status -> {
            var managed = loadInTenant(admin.tenantId(), target);
            if (!managed.isSuspended()) {
                return new Result(managed, managed.username() + " is not suspended.");
            }
            long tenantId = managed.tenantId();
            long userId = managed.id();
            String subject = managed.subject();

            users.updateSuspension(userId, null, null, null);
            var updated = users.findByIdAndTenantId(userId, tenantId).orElse(managed);

            log.info("Account restored in tenant {}: {} by {}", tenantId, updated.username(), admin.username());
            TxCallbacks.afterCommit(status, () -> suspensions.unsuspend(tenantId, userId, subject));
            unsuspended[0] = true;
            return new Result(updated, updated.username() + " restored.");
        });
        if (unsuspended[0]) {
            audit.recordOnUser(admin, AdminAudit.UNSUSPEND, result.user(), detail("suspension lifted in workspace"));
        }
        return result;
    }

    private User loadInTenant(Long adminTenantId, User target) {
        if (target.id() == null || adminTenantId == null || !Objects.equals(adminTenantId, target.tenantId())) {
            throw new ResourceNotFoundException("User not found");
        }
        return users.findByIdAndTenantIdForUpdate(target.id(), adminTenantId)
                .orElseThrow(() -> new ResourceNotFoundException("User " + target.id() + " not found"));
    }

    private static String detail(String detail) {
        return detail.length() <= MAX_DETAIL ? detail : detail.substring(0, MAX_DETAIL);
    }

    private static @Nullable String truncate(@Nullable String note) {
        if (note == null) return null;
        var trimmed = note.strip();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= MAX_NOTE ? trimmed : trimmed.substring(0, MAX_NOTE);
    }

    public record Result(User user, String summary) {}
}
