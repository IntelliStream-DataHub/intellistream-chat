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
import ai.intellistream.chat.security.OidcSessionRefreshService;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.TxCallbacks;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Inject;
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
 * refreshes their OIDC session. {@link #suspend} intentionally refuses to suspend an account whose
 * cached {@code users.admin} flag is {@code true} so two active workspace admins can never mutually
 * lock each other out of {@code /admin}. When a departing administrator has been removed from the
 * organization or demoted from {@code /workspace-admins} in Keycloak and has not logged back in
 * (leaving stale {@code users.admin = true} and potentially active personal API keys), another
 * workspace admin can invoke {@link #revokeCredentials(User, User, String)}: it marks the target
 * subject for immediate Keycloak OIDC revalidation (blocking new personal API-key creation until
 * Keycloak re-verifies membership), revokes all tenant-scoped personal API keys, and closes live
 * WebSockets with {@link WsHub#TOKEN_EXPIRED_CLOSE} so any live browser tab immediately probes
 * {@code /api/session} and triggers the forced refresh without locking out an active peer admin.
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
    private final @Nullable OidcSessionRefreshService oidcSessionRefresh;
    private final SynchronousTransactionManager<Connection> txManager;

    @Inject
    public BanService(UserRepository users,
                      AuditService audit,
                      SuspensionRegistry suspensions,
                      WsHub wsHub,
                      @Nullable ApiKeyRepository apiKeys,
                      @Nullable OidcSessionRefreshService oidcSessionRefresh,
                      SynchronousTransactionManager<Connection> txManager) {
        this.users = users;
        this.audit = audit;
        this.suspensions = suspensions;
        this.wsHub = wsHub;
        this.apiKeys = apiKeys;
        this.oidcSessionRefresh = oidcSessionRefresh;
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

    /**
     * Immediately marks {@code target}'s OIDC subject for forced Keycloak revalidation, revokes
     * all tenant-scoped personal API keys, and closes live WebSockets (using
     * {@link WsHub#TOKEN_EXPIRED_CLOSE} so any live browser tab probes {@code /api/session} and
     * runs the forced refresh immediately rather than waiting for {@code org-refresh-interval}).
     *
     * <p>Unlike {@link #suspend}, this method intentionally permits targeting another user whose
     * cached {@code users.admin} flag is still {@code true} — closing the departing-admin gap where
     * an offboarded admin could otherwise keep using long-lived API keys or mint new ones from a
     * cached browser session — while remaining safe against mutual admin lockout because any
     * still-authorized peer admin simply re-authenticates seamlessly via Keycloak.
     */
    public Result revokeCredentials(User admin, User target, @Nullable String note) {
        Objects.requireNonNull(admin, "admin");
        Objects.requireNonNull(target, "target");
        long[] revokedKeysHolder = new long[1];
        User managed = txManager.executeWrite(status -> {
            var row = loadInTenant(admin.tenantId(), target);
            if (Objects.equals(admin.id(), row.id())) {
                throw new PublicBadRequestException("Manage your own API keys from your profile page.");
            }
            // Mark forced revalidation while holding the `users FOR UPDATE` row lock (shared with
            // ApiKeyService.create's locked pre-insert check) so neither a concurrent browser
            // request nor a pre-revocation Bearer JWT can mint a surviving API key in the race window.
            if (oidcSessionRefresh != null) {
                oidcSessionRefresh.forceRevalidationForSubject(row.subject());
            }
            long tenantId = row.tenantId();
            long userId = row.id();
            if (apiKeys != null) {
                revokedKeysHolder[0] = apiKeys.revokeAllForTenantUser(tenantId, userId, Instant.now());
            }
            return row;
        });

        int closedSockets = wsHub.closeAllForUser(managed.id(), WsHub.TOKEN_EXPIRED_CLOSE);
        long revokedKeys = revokedKeysHolder[0];
        String truncatedNote = truncate(note);
        log.info("Revoked credentials in tenant {} for {} by {} (apiKeys={}, wsSessions={})",
                managed.tenantId(), managed.username(), admin.username(), revokedKeys, closedSockets);
        audit.recordOnUser(admin, AdminAudit.REVOKE_CREDENTIALS, managed,
                detail("revoked " + revokedKeys + " API key(s), closed " + closedSockets
                        + " live session(s), and forced OIDC revalidation"
                        + (truncatedNote == null ? "" : "; note: " + truncatedNote)));
        String summary = "Revoked " + revokedKeys + " API key(s) and closed " + closedSockets
                + " live session(s) for " + managed.username() + ".";
        return new Result(managed, summary);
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
