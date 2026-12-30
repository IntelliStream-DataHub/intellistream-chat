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
import ai.intellistream.chat.repository.AdminAuditRepository;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.TransactionDefinition;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.util.List;

/**
 * Append-only administrative audit log. Writes in a {@code REQUIRES_NEW} transaction and never
 * throws so audit failures never abort an operator's moderation action.
 */
@Singleton
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final AdminAuditRepository repository;
    private final SynchronousTransactionManager<Connection> txManager;

    public AuditService(AdminAuditRepository repository,
                        SynchronousTransactionManager<Connection> txManager) {
        this.repository = repository;
        this.txManager = txManager;
    }

    public void record(@Nullable User actor, String action, @Nullable User targetUser,
                       @Nullable String targetRef, @Nullable String detail) {
        try {
            txManager.execute(TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW), status -> {
                repository.save(AdminAudit.createNew(
                        actor == null ? null : actor.id(),
                        action,
                        targetUser == null ? null : targetUser.id(),
                        targetRef,
                        detail));
                return null;
            });
        } catch (RuntimeException e) {
            log.error("AUDIT WRITE FAILED action={} actor={} target={} detail={}",
                    action,
                    actor != null ? actor.username() : "system",
                    targetUser != null ? targetUser.username() : targetRef,
                    detail, e);
        }
    }

    public void recordOnUser(@Nullable User actor, String action, User targetUser, @Nullable String detail) {
        record(actor, action, targetUser, null, detail);
    }

    @ReadOnly
    public List<AdminAudit> recent(int limit, int offset) {
        return repository.findRecentPaged(Math.clamp(limit, 1, 200), Math.max(0, offset));
    }

    @ReadOnly
    public List<AdminAudit> forUser(Long userId, int limit, int offset) {
        return repository.findByTargetUserPaged(userId, Math.clamp(limit, 1, 200), Math.max(0, offset));
    }
}
