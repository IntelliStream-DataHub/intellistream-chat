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
        // Each DB read runs in its own short primary-DB (executeWrite) transaction rather than
        // wrapping the entire rebuild in one transaction: avoids replica lag without holding a
        // long-running Postgres snapshot/xmin horizon or pinning a Hikari connection during I/O.
        var schemaStale = messageIndex.schemaOutdated();
        if (messageIndex.isEmpty() || schemaStale) {
            if (schemaStale && !messageIndex.isEmpty()) {
                log.info("Lucene index predates document schema v{}; rebuilding from Postgres…",
                        MessageIndexService.SCHEMA_VERSION);
            }
            if (schemaStale || txManager.executeWrite(status -> messageRepository.countLive()) > 0) {
                log.info("Rebuilding Lucene index from messages table (streaming, {} per page)…", PAGE_SIZE);
                messageIndex.rebuild(this::streamingIterator);
            }
        } else {
            reconcileTail();
        }
        reconcileConversationTail();
        messageIndex.markSchemaCurrent();
    }

    private void reconcileTail() {
        var indexIds = messageIndex.allIndexedIds();
        var dbIds = txManager.executeWrite(status -> new HashSet<>(messageRepository.findAllLiveIds()));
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
            var docs = txManager.executeWrite(status -> {
                var rows = messageRepository.findIndexRowsByIds(batch);
                var filenames = MessageIndexService.groupFilenames(messageRepository.findIndexFilenamesByIds(batch));
                return MessageIndexService.IndexedMessage.fromRows(rows, filenames);
            });
            messageIndex.reindex(docs);
        }
    }

    private void reconcileConversationTail() {
        var indexIds = messageIndex.allIndexedConversationIds();
        var dbIds = txManager.executeWrite(status -> new HashSet<>(conversationMessageRepository.findAllIds()));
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
            var docs = txManager.executeWrite(status -> {
                var rows = conversationMessageRepository.findIndexRowsByIds(batch);
                var filenames = MessageIndexService.groupFilenames(
                        conversationMessageRepository.findIndexFilenamesByIds(batch));
                return MessageIndexService.IndexedConversationMessage.fromRows(rows, filenames);
            });
            messageIndex.reindexConversations(docs);
        }
    }

    private Iterator<MessageIndexService.IndexedMessage> streamingIterator() {
        return new Iterator<>() {
            private long lastId = 0;
            private Iterator<MessageIndexService.IndexedMessage> page = List.<MessageIndexService.IndexedMessage>of().iterator();
            private boolean exhausted = false;

            private void ensurePage() {
                if (page.hasNext() || exhausted) return;
                long cursor = lastId;
                var mapped = txManager.executeWrite(status -> {
                    var rows = messageRepository.findIndexRowsAfter(cursor, PAGE_SIZE);
                    if (rows.isEmpty()) {
                        return List.<MessageIndexService.IndexedMessage>of();
                    }
                    var ids = rows.stream().map(MessageIndexRow::id).toList();
                    var filenames = MessageIndexService.groupFilenames(messageRepository.findIndexFilenamesByIds(ids));
                    return MessageIndexService.IndexedMessage.fromRows(rows, filenames);
                });
                if (mapped.isEmpty()) {
                    exhausted = true;
                    return;
                }
                lastId = mapped.getLast().id();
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
