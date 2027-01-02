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

package ai.intellistream.chat.service;

import java.util.Collection;
import java.util.List;

/**
 * Decoupled search-index hook implemented by {@code DefaultMessageIndexHook} (embedded Lucene 10.5).
 * Defaults to a no-op until the Lucene bean is registered.
 */
public interface MessageIndexHook {

    record IndexedMessage(long id, long tenantId, long channelId, String authorUsername,
                          String bodyMarkdown, List<String> filenames) {}

    default void indexChannelMessage(long messageId, long tenantId, long channelId,
                                     String authorUsername, String bodyMarkdown, List<String> filenames) {}

    default void indexNewChannelMessages(List<IndexedMessage> batch) {}

    default void deleteChannelMessages(Collection<Long> messageIds) {}

    default void indexConversationMessage(long messageId, long tenantId, long conversationId,
                                          String authorUsername, String bodyMarkdown, List<String> filenames) {}

    default void indexNewConversationMessage(long messageId, long tenantId, long conversationId,
                                             String authorUsername, String bodyMarkdown, List<String> filenames) {}

    default void deleteConversationMessages(Collection<Long> messageIds) {}

    default void reindexAuthorMessages(long authorId) {}

    MessageIndexHook NOOP = new MessageIndexHook() {};
}
