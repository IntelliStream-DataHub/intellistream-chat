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
import ai.intellistream.chat.repository.AttachmentCreditRow;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.service.AttachmentService;
import io.micronaut.context.annotation.Value;
import io.micronaut.scheduling.annotation.Scheduled;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.TransactionDefinition;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Hard-deletes messages that have been soft-deleted longer than {@code ichat.moderation.retention-days},
 * in bounded {@code REQUIRES_NEW} batches, reclaiming attachment files, crediting storage quotas,
 * and writing one {@link AdminAudit#RETENTION_PURGE} entry per affected tenant so no tenant ever
 * sees another tenant's purge counts.
 *
 * <p><strong>Lock &amp; transaction invariants:</strong> Locks {@code messages(id ASC)} before
 * {@code attachments(id ASC)} before {@code user_storage(user_id ASC)} — matching
 * {@code ChannelService.destroy}, {@code MessageService.delete}, and {@code UserFileService.delete}
 * to stay deadlock-free. Writes {@link AuditService} entries strictly after the batch transactions
 * complete so {@code REQUIRES_NEW} audit writes never nest inside an open batch transaction.
 */
@Singleton
public class RetentionPurgeScheduler {

    private static final Logger log = LoggerFactory.getLogger(RetentionPurgeScheduler.class);

    private final MessageRepository messages;
    private final AttachmentRepository attachments;
    private final MessageIndexService messageIndex;
    private final AuditService audit;
    private final AttachmentService attachmentFiles;
    private final StorageQuotaService quotas;
    private final SynchronousTransactionManager<Connection> txManager;

    private final boolean enabled;
    private final int retentionDays;
    private final int batchSize;
    private final int maxBatches;

    public RetentionPurgeScheduler(MessageRepository messages,
                                   AttachmentRepository attachments,
                                   MessageIndexService messageIndex,
                                   AuditService audit,
                                   AttachmentService attachmentFiles,
                                   StorageQuotaService quotas,
                                   SynchronousTransactionManager<Connection> txManager,
                                   @Value("${ichat.moderation.purge-enabled:true}") boolean enabled,
                                   @Value("${ichat.moderation.retention-days:30}") int retentionDays,
                                   @Value("${ichat.moderation.purge-batch-size:500}") int batchSize,
                                   @Value("${ichat.moderation.purge-max-batches:200}") int maxBatches) {
        this.messages = messages;
        this.attachments = attachments;
        this.messageIndex = messageIndex;
        this.audit = audit;
        this.attachmentFiles = attachmentFiles;
        this.quotas = quotas;
        this.txManager = txManager;
        this.enabled = enabled;
        this.retentionDays = retentionDays;
        this.batchSize = Math.max(1, batchSize);
        this.maxBatches = Math.max(1, maxBatches);
    }

    @Scheduled(fixedDelay = "${ichat.moderation.purge-interval-ms:3600000}ms",
               initialDelay = "${ichat.moderation.purge-initial-delay-ms:600000}ms")
    public void purgeExpired() {
        if (!enabled || retentionDays <= 0) {
            return;
        }
        purgeDeletedBefore(Instant.now().minus(Duration.ofDays(retentionDays)));
    }

    private record BatchResult(List<Long> deletedIds, List<String> fileKeys,
                               int deletedCount, Map<Long, Integer> countsByTenant) {}

    public int purgeDeletedBefore(Instant cutoff) {
        int purged = 0;
        int batches = 0;
        Map<Long, Integer> purgedByTenant = new TreeMap<>();
        try {
            while (batches < maxBatches) {
                var result = txManager.execute(
                        TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                        status -> {
                            // Select candidate IDs without locks, then lock candidates AND their
                            // child replies together in one strict messages(id ASC) FOR UPDATE query
                            // BEFORE locking attachments, matching the messages(id ASC) -> attachments(id ASC)
                            // hierarchy. Re-verify eligibility and absence of live child replies under lock.
                            var candidates = messages.findPurgeableIds(cutoff, batchSize);
                            if (candidates.isEmpty()) {
                                return new BatchResult(List.of(), List.of(), 0, Map.of());
                            }
                            var candidateSet = new HashSet<>(candidates);
                            var locked = messages.lockCandidatesAndReplies(candidates, cutoff);
                            var parentsWithLiveReplies = new HashSet<Long>();
                            var stillEligible = new HashSet<Long>();
                            var tenantById = new HashMap<Long, Long>(locked.size());
                            for (var row : locked) {
                                if (row.tenantId() != null) {
                                    tenantById.put(row.id(), row.tenantId());
                                }
                                if (row.live() && row.parentId() != null) {
                                    parentsWithLiveReplies.add(row.parentId());
                                }
                                if (candidateSet.contains(row.id()) && row.eligible()) {
                                    stillEligible.add(row.id());
                                }
                            }
                            List<Long> batch = candidates.stream()
                                    .filter(id -> stillEligible.contains(id) && !parentsWithLiveReplies.contains(id))
                                    .toList();
                            if (batch.isEmpty()) {
                                return new BatchResult(List.of(), List.of(), 0, Map.of());
                            }
                            var batchSet = new HashSet<>(batch);
                            var allDeletedIds = new LinkedHashSet<>(batch);
                            for (var row : locked) {
                                if (!row.live() && row.parentId() != null && batchSet.contains(row.parentId())) {
                                    allDeletedIds.add(row.id());
                                }
                            }
                            var batchCountsByTenant = new HashMap<Long, Integer>();
                            for (Long id : batch) {
                                Long tid = tenantById.get(id);
                                if (tid != null) {
                                    batchCountsByTenant.merge(tid, 1, Integer::sum);
                                }
                            }
                            attachments.lockByMessageIdsIncludingReplies(batch);
                            var doomed = attachments.findLiveCreditsByMessageIdsIncludingReplies(batch);
                            long deleted = messages.deleteByIdIn(batch);
                            if (!doomed.isEmpty()) {
                                var credits = new HashMap<Long, Long>();
                                for (var row : doomed) {
                                    if (row.authorId() != null && row.sizeBytes() > 0) {
                                        credits.merge(row.authorId(), row.sizeBytes(), Long::sum);
                                    }
                                }
                                quotas.releaseAll(credits);
                            }
                            return new BatchResult(
                                    new ArrayList<>(allDeletedIds),
                                    doomed.stream().map(AttachmentCreditRow::storageKey).toList(),
                                    (int) deleted,
                                    batchCountsByTenant);
                        });
                if (result.deletedIds().isEmpty()) {
                    break;
                }
                batches++;
                purged += result.deletedCount();
                result.countsByTenant().forEach((tid, cnt) -> purgedByTenant.merge(tid, cnt, Integer::sum));
                dropFromIndex(result.deletedIds());
                deleteFiles(result.fileKeys());
            }
        } catch (RuntimeException e) {
            log.error("Retention purge failed after removing {} message(s); will retry next run",
                    purged, e);
        }
        if (purged == 0) {
            return 0;
        }
        if (batches >= maxBatches) {
            log.info("Retention purge hit its per-run batch cap ({}); {} message(s) removed, "
                    + "remainder deferred to the next run", maxBatches, purged);
        }
        for (var entry : purgedByTenant.entrySet()) {
            audit.record(entry.getKey(), null, AdminAudit.RETENTION_PURGE, null, null,
                    "purged " + entry.getValue() + " message(s) removed before " + cutoff);
        }
        log.info("Retention purge removed {} message(s) across {} tenant(s) soft-deleted before {}",
                purged, purgedByTenant.size(), cutoff);
        return purged;
    }

    private void dropFromIndex(List<Long> ids) {
        try {
            messageIndex.deleteAll(ids);
        } catch (RuntimeException e) {
            log.warn("Purged {} message(s) but failed to drop them from the search index", ids.size(), e);
        }
    }

    private void deleteFiles(List<String> storageKeys) {
        if (storageKeys.isEmpty()) {
            return;
        }
        try {
            attachmentFiles.deleteFiles(storageKeys);
        } catch (RuntimeException e) {
            log.warn("Purged {} attachment(s) but failed to remove their files", storageKeys.size(), e);
        }
    }
}
