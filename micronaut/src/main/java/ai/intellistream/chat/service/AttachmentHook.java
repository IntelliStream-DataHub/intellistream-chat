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

import ai.intellistream.chat.web.dto.AttachmentDto;
import ai.intellistream.chat.web.dto.ConversationAttachmentDto;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Decoupled attachment & storage-quota hook implemented by {@code AttachmentService},
 * {@code ConversationAttachmentService}, and {@code StorageQuotaService} in Step 5C.
 */
public interface AttachmentHook {

    default Map<Long, List<AttachmentDto>> findForChannelMessages(Collection<Long> messageIds) {
        return Map.of();
    }

    default List<AttachmentDto> findForChannelMessage(long messageId) {
        return findForChannelMessages(List.of(messageId)).getOrDefault(messageId, List.of());
    }

    default Map<Long, List<ConversationAttachmentDto>> findForConversationMessages(
            long conversationId, Collection<Long> messageIds) {
        return Map.of();
    }

    default List<ConversationAttachmentDto> findForConversationMessage(long conversationId, long messageId) {
        return findForConversationMessages(conversationId, List.of(messageId))
                .getOrDefault(messageId, List.of());
    }

    default void deleteChannelFiles(Collection<String> storageKeys) {}

    default void deleteConversationFiles(Collection<String> storageKeys) {}

    default void releaseQuotaCredits(Map<Long, Long> bytesByUserId) {}

    AttachmentHook NOOP = new AttachmentHook() {};
}
