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
import ai.intellistream.chat.service.MessageIndexHook;
import jakarta.inject.Singleton;

import java.util.Collection;
import java.util.List;

/**
 * Bridges {@link MessageIndexHook} (used by core write services and {@code UserService}) to
 * {@link MessageIndexService} without circular bean dependencies.
 */
@Singleton
public class DefaultMessageIndexHook implements MessageIndexHook {

    private final MessageIndexService index;
    private final MessageRepository messages;
    private final ConversationMessageRepository conversationMessages;

    public DefaultMessageIndexHook(MessageIndexService index,
                                   MessageRepository messages,
                                   ConversationMessageRepository conversationMessages) {
        this.index = index;
        this.messages = messages;
        this.conversationMessages = conversationMessages;
    }

    @Override
    public void indexChannelMessage(long messageId, long tenantId, long channelId,
                                    String authorUsername, String bodyMarkdown, List<String> filenames) {
        index.index(messageId, tenantId, channelId, authorUsername, bodyMarkdown, filenames);
    }

    @Override
    public void indexNewChannelMessages(List<IndexedMessage> batch) {
        if (batch.isEmpty()) return;
        var mapped = batch.stream()
                .map(r -> new MessageIndexService.IndexedMessage(
                        r.id(), r.tenantId(), r.channelId(), r.authorUsername(), r.bodyMarkdown(), r.filenames()))
                .toList();
        index.indexNew(mapped);
    }

    @Override
    public void deleteChannelMessages(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        index.deleteAll(messageIds);
    }

    @Override
    public void indexConversationMessage(long messageId, long tenantId, long conversationId,
                                         String authorUsername, String bodyMarkdown, List<String> filenames) {
        index.indexConversationMessage(messageId, tenantId, conversationId, authorUsername, bodyMarkdown, filenames);
    }

    @Override
    public void indexNewConversationMessage(long messageId, long tenantId, long conversationId,
                                            String authorUsername, String bodyMarkdown, List<String> filenames) {
        index.indexNewConversationMessage(messageId, tenantId, conversationId, authorUsername, bodyMarkdown, filenames);
    }

    @Override
    public void deleteConversationMessages(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        index.deleteAllConversationMessages(messageIds);
    }

    private static final int REINDEX_CHUNK_SIZE = 5000;

    @Override
    public void reindexAuthorMessages(long authorId) {
        var chRows = messages.findIndexRowsByAuthorId(authorId);
        for (int i = 0; i < chRows.size(); i += REINDEX_CHUNK_SIZE) {
            var batch = chRows.subList(i, Math.min(i + REINDEX_CHUNK_SIZE, chRows.size()));
            var ids = batch.stream().map(MessageIndexRow::id).toList();
            var filenames = MessageIndexService.groupFilenames(messages.findIndexFilenamesByIds(ids));
            index.reindex(MessageIndexService.IndexedMessage.fromRows(batch, filenames));
        }
        var dmRows = conversationMessages.findIndexRowsByAuthorId(authorId);
        for (int i = 0; i < dmRows.size(); i += REINDEX_CHUNK_SIZE) {
            var batch = dmRows.subList(i, Math.min(i + REINDEX_CHUNK_SIZE, dmRows.size()));
            var ids = batch.stream().map(MessageIndexRow::id).toList();
            var filenames = MessageIndexService.groupFilenames(conversationMessages.findIndexFilenamesByIds(ids));
            index.reindexConversations(MessageIndexService.IndexedConversationMessage.fromRows(batch, filenames));
        }
    }
}
