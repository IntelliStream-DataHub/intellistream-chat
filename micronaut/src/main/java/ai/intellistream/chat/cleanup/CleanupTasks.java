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

package ai.intellistream.chat.cleanup;

import ai.intellistream.chat.linkpreview.LinkPreviewService;
import ai.intellistream.chat.repository.AppSettingsRepository;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.AvatarService;
import io.micronaut.context.annotation.Value;
import io.micronaut.scheduling.annotation.Scheduled;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Scheduled backstop sweeps reconciling on-disk storage (attachments, avatars, branding logos,
 * link-preview images — walking both legacy flat keys and {@code {tenantId}/{key}} subdirs) and
 * the Lucene search index against the primary database.
 */
@Singleton
public class CleanupTasks {

    private static final Logger log = LoggerFactory.getLogger(CleanupTasks.class);
    private static final int REINDEX_BATCH = 500;

    private final CleanupProperties props;
    private final AttachmentService attachmentService;
    private final AvatarService avatarService;
    private final AttachmentRepository attachmentRepo;
    private final ConversationAttachmentRepository convAttachmentRepo;
    private final UserRepository userRepo;
    private final AppSettingsRepository appSettingsRepo;
    private final MessageRepository messageRepo;
    private final ConversationMessageRepository conversationMessageRepo;
    private final MessageIndexService messageIndex;
    private final LinkPreviewService linkPreviews;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Path brandingRoot;

    @Inject
    public CleanupTasks(CleanupProperties props,
                        AttachmentService attachmentService,
                        AvatarService avatarService,
                        AttachmentRepository attachmentRepo,
                        ConversationAttachmentRepository convAttachmentRepo,
                        UserRepository userRepo,
                        AppSettingsRepository appSettingsRepo,
                        MessageRepository messageRepo,
                        ConversationMessageRepository conversationMessageRepo,
                        MessageIndexService messageIndex,
                        LinkPreviewService linkPreviews,
                        SynchronousTransactionManager<Connection> txManager,
                        @Value("${ichat.branding.dir:./data/branding}") String brandingDir) {
        this.props = props;
        this.attachmentService = attachmentService;
        this.avatarService = avatarService;
        this.attachmentRepo = attachmentRepo;
        this.convAttachmentRepo = convAttachmentRepo;
        this.userRepo = userRepo;
        this.appSettingsRepo = appSettingsRepo;
        this.messageRepo = messageRepo;
        this.conversationMessageRepo = conversationMessageRepo;
        this.messageIndex = messageIndex;
        this.linkPreviews = linkPreviews;
        this.txManager = txManager;
        this.brandingRoot = Path.of(brandingDir).toAbsolutePath().normalize();
    }

    /**
     * Runs live-key and Lucene-reconcile queries inside a writable transaction so they always hit
     * the primary DB rather than a lagging read replica (preventing a lagging replica from making
     * freshly uploaded files look like orphans).
     */
    private <T> T readPrimary(Supplier<T> work) {
        return txManager.executeWrite(status -> work.get());
    }

    @Scheduled(fixedDelay = "${ichat.cleanup.file-sweep-ms:3600000}ms",
               initialDelay = "${ichat.cleanup.initial-delay-ms:300000}ms")
    public void sweepOrphanFiles() {
        if (!props.isEnabled()) return;
        sweepDir("attachments", attachmentService.storageRoot(), () -> readPrimary(() -> {
            var live = new HashSet<>(attachmentRepo.findAllLiveStorageKeys());
            live.addAll(convAttachmentRepo.findAllLiveStorageKeys());
            return live;
        }));
        sweepDir("avatars", avatarService.storageRoot(),
                () -> readPrimary(() -> new HashSet<>(userRepo.findAllAvatarStorageKeys())));
        sweepDir("branding", brandingRoot,
                () -> readPrimary(() -> new HashSet<>(appSettingsRepo.findAllLogoPaths())));
        sweepDir("link-previews", linkPreviews.storageRoot(),
                () -> readPrimary(() -> new HashSet<>(linkPreviews.liveImageKeys())));
    }

    private void sweepDir(String label, Path root, Supplier<Set<String>> liveKeys) {
        if (!Files.isDirectory(root)) return;
        Set<String> live;
        try {
            live = liveKeys.get();
        } catch (RuntimeException e) {
            log.warn("[cleanup:{}] skipping — could not load the live key set", label, e);
            return;
        }
        // Safety valve: if the DB live-key set is empty, never delete files (protects against
        // misconfigured storage pointing at a fresh/empty database wiping another install's data).
        boolean liveEmpty = live.isEmpty();
        long graceCutoff = System.currentTimeMillis() - props.getGrace().toMillis();
        int[] counts = new int[2]; // [orphans, deleted]
        // Scan top-level regular files (legacy V21 flat keys) and immediate numeric tenant
        // subdirectories (`^[1-9][0-9]*$`) only — never follow symlinks and never descend into
        // unrelated volume directories such as `lost+found`, `.snapshots`, or backups.
        try (var topLevel = Files.list(root)) {
            for (var entry : (Iterable<Path>) topLevel::iterator) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    inspectCandidate(label, root, entry, live, liveEmpty, graceCutoff, counts);
                } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) && isNumericTenantDir(entry)) {
                    try (var sub = Files.list(entry)) {
                        for (var child : (Iterable<Path>) sub::iterator) {
                            if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                                inspectCandidate(label, root, child, live, liveEmpty, graceCutoff, counts);
                            }
                        }
                    } catch (IOException | UncheckedIOException e) {
                        log.warn("[cleanup:{}] skipping unreadable tenant directory {}", label, entry.getFileName(), e);
                    }
                }
            }
        } catch (IOException | UncheckedIOException e) {
            log.warn("[cleanup:{}] failed to list {}", label, root, e);
            return;
        }
        if (counts[0] > 0) {
            log.info("[cleanup:{}] {} orphan file(s){}", label, counts[0],
                    props.isDryRun() || liveEmpty ? " (none deleted)" : ", deleted " + counts[1]);
        }
    }

    static boolean isNumericTenantDir(Path entry) {
        Path fileName = entry.getFileName();
        if (fileName == null) return false;
        String name = fileName.toString();
        if (name.isEmpty() || name.charAt(0) < '1' || name.charAt(0) > '9') {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private void inspectCandidate(String label, Path root, Path path, Set<String> live,
                                  boolean liveEmpty, long graceCutoff, int[] counts) {
        var key = root.relativize(path).toString().replace('\\', '/');
        if (live.contains(key)) return;
        try {
            if (Files.getLastModifiedTime(path).toMillis() > graceCutoff) return;
        } catch (IOException e) {
            log.warn("[cleanup:{}] failed to stat {}", label, key, e);
            return;
        }
        counts[0]++;
        if (props.isDryRun() || liveEmpty) {
            log.info("[cleanup:{}] [{}] would delete orphan {}",
                    label, liveEmpty ? "empty-live-set, skipped" : "dry-run", key);
        } else {
            try {
                Files.deleteIfExists(path);
                counts[1]++;
            } catch (IOException e) {
                log.warn("[cleanup:{}] failed to delete {}", label, key, e);
            }
        }
    }

    @Scheduled(fixedDelay = "${ichat.cleanup.reconcile-ms:3600000}ms",
               initialDelay = "${ichat.cleanup.initial-delay-ms:300000}ms")
    public void reconcileSearchIndex() {
        if (!props.isEnabled()) return;
        var indexIds = messageIndex.allIndexedIds();
        Set<Long> dbIds;
        try {
            dbIds = readPrimary(() -> new HashSet<>(messageRepo.findAllLiveIds()));
        } catch (RuntimeException e) {
            log.warn("[cleanup:lucene] skipping reconcile — DB read failed", e);
            return;
        }
        var missing = new ArrayList<Long>();
        for (var id : dbIds) {
            if (!indexIds.contains(id)) missing.add(id);
        }
        var stale = new ArrayList<Long>();
        for (var id : indexIds) {
            if (!dbIds.contains(id)) stale.add(id);
        }
        if (missing.isEmpty() && stale.isEmpty()) return;
        if (props.isDryRun()) {
            log.info("[cleanup:lucene] [dry-run] would index {} missing + remove {} stale doc(s)",
                    missing.size(), stale.size());
            return;
        }
        if (!stale.isEmpty()) {
            messageIndex.deleteAll(stale);
        }
        for (int i = 0; i < missing.size(); i += REINDEX_BATCH) {
            var batch = missing.subList(i, Math.min(i + REINDEX_BATCH, missing.size()));
            var docs = readPrimary(() -> {
                var rows = messageRepo.findIndexRowsByIds(batch);
                var filenames = MessageIndexService.groupFilenames(messageRepo.findIndexFilenamesByIds(batch));
                return MessageIndexService.IndexedMessage.fromRows(rows, filenames);
            });
            messageIndex.reindex(docs);
        }
        log.info("[cleanup:lucene] reconciled: indexed {} missing, removed {} stale",
                missing.size(), stale.size());
    }

    @Scheduled(fixedDelay = "${ichat.cleanup.reconcile-ms:3600000}ms",
               initialDelay = "${ichat.cleanup.initial-delay-ms:300000}ms")
    public void reconcileConversationSearchIndex() {
        if (!props.isEnabled()) return;
        var indexIds = messageIndex.allIndexedConversationIds();
        Set<Long> dbIds;
        try {
            dbIds = readPrimary(() -> new HashSet<>(conversationMessageRepo.findAllIds()));
        } catch (RuntimeException e) {
            log.warn("[cleanup:lucene-dm] skipping reconcile — DB read failed", e);
            return;
        }
        var missing = new ArrayList<Long>();
        for (var id : dbIds) {
            if (!indexIds.contains(id)) missing.add(id);
        }
        var stale = new ArrayList<Long>();
        for (var id : indexIds) {
            if (!dbIds.contains(id)) stale.add(id);
        }
        if (missing.isEmpty() && stale.isEmpty()) return;
        if (props.isDryRun()) {
            log.info("[cleanup:lucene-dm] [dry-run] would index {} missing + remove {} stale doc(s)",
                    missing.size(), stale.size());
            return;
        }
        if (!stale.isEmpty()) {
            messageIndex.deleteAllConversationMessages(stale);
        }
        for (int i = 0; i < missing.size(); i += REINDEX_BATCH) {
            var batch = missing.subList(i, Math.min(i + REINDEX_BATCH, missing.size()));
            var docs = readPrimary(() -> {
                var rows = conversationMessageRepo.findIndexRowsByIds(batch);
                var filenames = MessageIndexService.groupFilenames(conversationMessageRepo.findIndexFilenamesByIds(batch));
                return MessageIndexService.IndexedConversationMessage.fromRows(rows, filenames);
            });
            messageIndex.reindexConversations(docs);
        }
        log.info("[cleanup:lucene-dm] reconciled: indexed {} missing, removed {} stale",
                missing.size(), stale.size());
    }
}
