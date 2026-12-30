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

package ai.intellistream.chat.search;

import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.MessageIndexRow;
import ai.intellistream.chat.repository.MessageRepository;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.runtime.server.event.ServerStartupEvent;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;

/**
 * On startup, rebuilds the Lucene index if empty or predating {@link MessageIndexService#SCHEMA_VERSION},
 * or reconciles any crash tail between Postgres and the on-disk index.
 */
@Singleton
public class LuceneBootstrap implements ApplicationEventListener<ServerStartupEvent> {

    private static final Logger log = LoggerFactory.getLogger(LuceneBootstrap.class);
    private static final int PAGE_SIZE = 5000;

    private final MessageIndexService messageIndex;
    private final MessageRepository messageRepository;
    private final ConversationMessageRepository conversationMessageRepository;
    private final SynchronousTransactionManager<Connection> txManager;

    public LuceneBootstrap(MessageIndexService messageIndex,
                           MessageRepository messageRepository,
                           ConversationMessageRepository conversationMessageRepository,
                           SynchronousTransactionManager<Connection> txManager) {
        this.messageIndex = messageIndex;
        this.messageRepository = messageRepository;
        this.conversationMessageRepository = conversationMessageRepository;
        this.txManager = txManager;
    }

    @Override
    public void onApplicationEvent(ServerStartupEvent event) {
        rebuildOrReconcile();
    }

    public void rebuildOrReconcile() {
        // Non-readOnly transaction so reconcile always reads from the primary DB, never a lagging replica.
        txManager.executeWrite(status -> {
            var schemaStale = messageIndex.schemaOutdated();
            if (messageIndex.isEmpty() || schemaStale) {
                if (schemaStale && !messageIndex.isEmpty()) {
                    log.info("Lucene index predates document schema v{}; rebuilding from Postgres…",
                            MessageIndexService.SCHEMA_VERSION);
                }
                if (schemaStale || messageRepository.countLive() > 0) {
                    log.info("Rebuilding Lucene index from messages table (streaming, {} per page)…", PAGE_SIZE);
                    messageIndex.rebuild(this::streamingIterator);
                }
            } else {
                reconcileTail();
            }
            reconcileConversationTail();
            messageIndex.markSchemaCurrent();
            return null;
        });
    }

    private void reconcileTail() {
        var indexIds = messageIndex.allIndexedIds();
        var dbIds = new HashSet<>(messageRepository.findAllLiveIds());
        var missing = new ArrayList<Long>();
        for (var id : dbIds) {
            if (!indexIds.contains(id)) missing.add(id);
        }
        var stale = new ArrayList<Long>();
        for (var id : indexIds) {
            if (!dbIds.contains(id)) stale.add(id);
        }
        if (missing.isEmpty() && stale.isEmpty()) return;
        log.info("Startup index reconcile: re-indexing {} missing, dropping {} stale doc(s)",
                missing.size(), stale.size());
        if (!stale.isEmpty()) {
            messageIndex.deleteAll(stale);
        }
        for (int i = 0; i < missing.size(); i += PAGE_SIZE) {
            var batch = missing.subList(i, Math.min(i + PAGE_SIZE, missing.size()));
            var rows = messageRepository.findIndexRowsByIds(batch);
            var filenames = MessageIndexService.groupFilenames(messageRepository.findIndexFilenamesByIds(batch));
            messageIndex.reindex(MessageIndexService.IndexedMessage.fromRows(rows, filenames));
        }
    }

    private void reconcileConversationTail() {
        var indexIds = messageIndex.allIndexedConversationIds();
        var dbIds = new HashSet<>(conversationMessageRepository.findAllIds());
        var missing = new ArrayList<Long>();
        for (var id : dbIds) {
            if (!indexIds.contains(id)) missing.add(id);
        }
        var stale = new ArrayList<Long>();
        for (var id : indexIds) {
            if (!dbIds.contains(id)) stale.add(id);
        }
        if (missing.isEmpty() && stale.isEmpty()) return;
        log.info("Startup conversation index reconcile: indexing {} missing, dropping {} stale doc(s)",
                missing.size(), stale.size());
        if (!stale.isEmpty()) {
            messageIndex.deleteAllConversationMessages(stale);
        }
        for (int i = 0; i < missing.size(); i += PAGE_SIZE) {
            var batch = missing.subList(i, Math.min(i + PAGE_SIZE, missing.size()));
            var rows = conversationMessageRepository.findIndexRowsByIds(batch);
            var filenames = MessageIndexService.groupFilenames(
                    conversationMessageRepository.findIndexFilenamesByIds(batch));
            messageIndex.reindexConversations(
                    MessageIndexService.IndexedConversationMessage.fromRows(rows, filenames));
        }
    }

    private Iterator<MessageIndexService.IndexedMessage> streamingIterator() {
        return new Iterator<>() {
            private long lastId = 0;
            private Iterator<MessageIndexService.IndexedMessage> page = List.<MessageIndexService.IndexedMessage>of().iterator();
            private boolean exhausted = false;

            private void ensurePage() {
                if (page.hasNext() || exhausted) return;
                var rows = messageRepository.findIndexRowsAfter(lastId, PAGE_SIZE);
                if (rows.isEmpty()) {
                    exhausted = true;
                    return;
                }
                var ids = rows.stream().map(MessageIndexRow::id).toList();
                var filenames = MessageIndexService.groupFilenames(messageRepository.findIndexFilenamesByIds(ids));
                var mapped = MessageIndexService.IndexedMessage.fromRows(rows, filenames);
                lastId = ids.getLast();
                page = mapped.iterator();
            }

            @Override
            public boolean hasNext() {
                ensurePage();
                return page.hasNext();
            }

            @Override
            public MessageIndexService.IndexedMessage next() {
                ensurePage();
                return page.next();
            }
        };
    }
}
