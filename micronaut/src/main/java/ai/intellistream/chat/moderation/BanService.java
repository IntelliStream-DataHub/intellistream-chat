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
 * Suspending and restoring accounts with immediate in-memory registry enforcement,
 * WebSocket session eviction, API-key revocation, optional Keycloak write-through, and auditing.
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
    private final KeycloakAdminClient keycloak;
    private final @Nullable ApiKeyRepository apiKeys;
    private final SynchronousTransactionManager<Connection> txManager;

    public BanService(UserRepository users,
                      AuditService audit,
                      SuspensionRegistry suspensions,
                      WsHub wsHub,
                      KeycloakAdminClient keycloak,
                      @Nullable ApiKeyRepository apiKeys,
                      SynchronousTransactionManager<Connection> txManager) {
        this.users = users;
        this.audit = audit;
        this.suspensions = suspensions;
        this.wsHub = wsHub;
        this.keycloak = keycloak;
        this.apiKeys = apiKeys;
        this.txManager = txManager;
    }

    public Result suspend(User admin, User target, @Nullable String note) {
        Objects.requireNonNull(admin, "admin");
        Objects.requireNonNull(target, "target");
        return txManager.executeWrite(status -> {
            var managed = load(target);
            if (Objects.equals(admin.id(), managed.id())) {
                throw new PublicBadRequestException("You cannot suspend your own account.");
            }
            if (managed.admin()) {
                throw new PublicBadRequestException(
                        "Administrators cannot be suspended here — remove their admin role in Keycloak first.");
            }
            if (managed.isSuspended()) {
                return new Result(managed, managed.username() + " is already suspended.");
            }

            // Registry before DB write so there is no gap; undo on rollback.
            TxCallbacks.afterRollback(status, () -> suspensions.unsuspend(managed));
            suspensions.suspend(managed);

            Instant now = Instant.now();
            String truncatedNote = truncate(note);
            users.updateSuspension(managed.id(), now, truncatedNote, admin.id());

            if (apiKeys != null) {
                apiKeys.revokeAllForUser(managed.id(), now);
            }

            int closed = wsHub.closeAllForUser(managed.id(), WsHub.SUSPENDED_CLOSE);
            var idp = keycloak.disableAndLogout(managed.subject());
            var updated = users.findById(managed.id()).orElse(managed);

            log.info("Account suspended: {} by {} ({} live session(s) closed; {})",
                    updated.username(), admin.username(), closed, idp.detail());
            String auditDetail = detail("suspended; closed " + closed + " live session(s); " + idp.detail()
                    + (truncatedNote == null ? "" : "; note: " + truncatedNote));
            TxCallbacks.afterCommit(status, () -> audit.recordOnUser(admin, AdminAudit.SUSPEND, updated, auditDetail));
            var summary = updated.username() + " suspended; " + closed + " live session(s) closed."
                    + (idp.failed() ? " Keycloak was NOT updated: " + idp.detail()
                            + " They can still obtain a fresh token until this is fixed." : "");
            return new Result(updated, summary);
        });
    }

    public Result unsuspend(User admin, User target) {
        Objects.requireNonNull(admin, "admin");
        Objects.requireNonNull(target, "target");
        return txManager.executeWrite(status -> {
            var managed = load(target);
            if (!managed.isSuspended()) {
                return new Result(managed, managed.username() + " is not suspended.");
            }
            users.updateSuspension(managed.id(), null, null, null);
            var updated = users.findById(managed.id()).orElse(managed);

            var idp = keycloak.setEnabled(updated.subject(), true);

            log.info("Account restored: {} by {} ({})", updated.username(), admin.username(), idp.detail());
            String auditDetail = detail("suspension lifted; " + idp.detail());
            TxCallbacks.afterCommit(status, () -> {
                suspensions.unsuspend(updated);
                audit.recordOnUser(admin, AdminAudit.UNSUSPEND, updated, auditDetail);
            });
            var summary = updated.username() + " restored."
                    + (idp.failed() ? " Keycloak was NOT re-enabled: " + idp.detail() : "");
            return new Result(updated, summary);
        });
    }

    private User load(User target) {
        if (target.id() == null) {
            throw new ResourceNotFoundException("Unsaved user cannot be suspended");
        }
        return users.findByIdForUpdate(target.id())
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
