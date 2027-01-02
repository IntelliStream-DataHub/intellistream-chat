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
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.security.ResourceNotFoundException;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.TransactionDefinition;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Per-tenant administrative soft-delete and restoration of messages in bounded {@code REQUIRES_NEW}
 * pages, keeping Lucene updated strictly after each page commits.
 */
@Singleton
public class MessageModerationService {

    private static final Logger log = LoggerFactory.getLogger(MessageModerationService.class);
    static final int PAGE_SIZE = 500;

    private final MessageRepository messages;
    private final UserRepository users;
    private final MessageIndexService messageIndex;
    private final AuditService audit;
    private final SynchronousTransactionManager<Connection> txManager;

    public MessageModerationService(MessageRepository messages,
                                    UserRepository users,
                                    MessageIndexService messageIndex,
                                    AuditService audit,
                                    SynchronousTransactionManager<Connection> txManager) {
        this.messages = messages;
        this.users = users;
        this.messageIndex = messageIndex;
        this.audit = audit;
        this.txManager = txManager;
    }

    public record MessageRef(Long messageId, Long channelId) {}

    public int deleteAllByAuthor(@Nullable User admin, User target) {
        Objects.requireNonNull(target, "target");
        requireSameTenantIfAdmin(admin, target.tenantId());
        var at = Instant.now();
        long cursor = 0;
        int removed = 0;
        try {
            while (true) {
                long afterId = cursor;
                var page = txManager.executeWrite(status ->
                        messages.findLiveIdsByAuthorAfter(target.id(), afterId, PAGE_SIZE));
                if (page.isEmpty()) {
                    break;
                }
                cursor = page.getLast();
                Long adminId = admin == null ? null : admin.id();
                long count = txManager.execute(
                        TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                        status -> messages.softDeleteByIds(page, at, adminId));
                removed += (int) count;
                dropFromIndex(page);
            }
        } finally {
            audit.recordOnUser(admin, AdminAudit.PURGE_MESSAGES, target,
                    "soft-deleted " + removed + " message(s)");
        }
        log.info("Moderation (tenant {}): {} removed {} message(s) by {}",
                target.tenantId(), admin != null ? admin.username() : "system", removed, target.username());
        return removed;
    }

    public int restoreAllByAuthor(@Nullable User admin, User target) {
        Objects.requireNonNull(target, "target");
        requireSameTenantIfAdmin(admin, target.tenantId());
        long cursor = 0;
        int restored = 0;
        try {
            while (true) {
                long afterId = cursor;
                var page = txManager.executeWrite(status ->
                        messages.findDeletedIdsByAuthorAfter(target.id(), afterId, PAGE_SIZE));
                if (page.isEmpty()) {
                    break;
                }
                cursor = page.getLast();
                long count = txManager.execute(
                        TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                        status -> messages.restoreByIds(page));
                restored += (int) count;
                reindex(page);
            }
        } finally {
            audit.recordOnUser(admin, AdminAudit.RESTORE_MESSAGES, target,
                    "restored " + restored + " message(s)");
        }
        log.info("Moderation (tenant {}): {} restored {} message(s) by {}",
                target.tenantId(), admin != null ? admin.username() : "system", restored, target.username());
        return restored;
    }

    private record ModerationOutcome(MessageRef ref, long tenantId, @Nullable User author, String detail) {}

    public MessageRef deleteOne(@Nullable User admin, Long messageId) {
        var outcome = txManager.execute(
                TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                status -> {
                    var message = load(admin, messageId);
                    boolean wasLive = !message.isDeleted();
                    if (wasLive) {
                        messages.softDeleteByIds(List.of(messageId), Instant.now(),
                                admin == null ? null : admin.id());
                    }
                    var author = users.findById(message.authorId()).orElse(null);
                    return new ModerationOutcome(
                            new MessageRef(messageId, message.channelId()),
                            message.tenantId(),
                            author,
                            wasLive ? "soft-deleted 1 message" : "already removed; no change");
                });
        // Record audit strictly outside the write transaction (AuditService uses REQUIRES_NEW).
        audit.record(outcome.tenantId(), admin, AdminAudit.DELETE_MESSAGE,
                outcome.author(), ref(messageId), outcome.detail());
        dropFromIndex(List.of(messageId));
        return outcome.ref();
    }

    public MessageRef restoreOne(@Nullable User admin, Long messageId) {
        var outcome = txManager.execute(
                TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                status -> {
                    var message = load(admin, messageId);
                    boolean wasDeleted = message.isDeleted();
                    if (wasDeleted) {
                        messages.restoreByIds(List.of(messageId));
                    }
                    var author = users.findById(message.authorId()).orElse(null);
                    return new ModerationOutcome(
                            new MessageRef(messageId, message.channelId()),
                            message.tenantId(),
                            author,
                            wasDeleted ? "restored 1 message" : "was not removed; no change");
                });
        // Record audit strictly outside the write transaction (AuditService uses REQUIRES_NEW).
        audit.record(outcome.tenantId(), admin, AdminAudit.RESTORE_MESSAGES,
                outcome.author(), ref(messageId), outcome.detail());
        reindex(List.of(messageId));
        return outcome.ref();
    }

    private Message load(@Nullable User admin, Long messageId) {
        var found = admin == null
                ? messages.findByIdIncludingDeleted(messageId)
                : messages.findByIdAndTenantIdIncludingDeleted(messageId, admin.tenantId());
        return found.orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
    }

    private static void requireSameTenantIfAdmin(@Nullable User admin, @Nullable Long targetTenantId) {
        if (admin != null && !Objects.equals(admin.tenantId(), targetTenantId)) {
            throw new ResourceNotFoundException("User not found");
        }
    }

    private static String ref(Long messageId) {
        return "message:" + messageId;
    }

    private void dropFromIndex(List<Long> ids) {
        try {
            messageIndex.deleteAll(ids);
        } catch (RuntimeException e) {
            log.warn("Removed {} message(s) but failed to drop them from the search index; "
                    + "they stay searchable until the next reconcile", ids.size(), e);
        }
    }

    private void reindex(List<Long> ids) {
        try {
            var docs = txManager.executeWrite(status -> {
                var rows = messages.findIndexRowsByIds(ids);
                var filenames = MessageIndexService.groupFilenames(messages.findIndexFilenamesByIds(ids));
                return MessageIndexService.IndexedMessage.fromRows(rows, filenames);
            });
            messageIndex.reindex(docs);
        } catch (RuntimeException e) {
            log.warn("Restored {} message(s) but failed to re-index them; they stay unsearchable "
                    + "until the next reconcile", ids.size(), e);
        }
    }
}
