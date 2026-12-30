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

import ai.intellistream.chat.domain.Attachment;
import ai.intellistream.chat.domain.ConversationAttachment;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.web.dto.AttachmentDto;
import ai.intellistream.chat.web.dto.ConversationAttachmentDto;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Wires {@link AttachmentHook} into {@link MessageService}, {@link ConversationService},
 * {@link ChannelService}, and controllers without introducing circular bean dependencies.
 */
@Singleton
public class DefaultAttachmentHook implements AttachmentHook {

    private final AttachmentRepository channelAttachments;
    private final ConversationAttachmentRepository conversationAttachments;
    private final StorageQuotaService quotas;
    private final Path storageRoot;

    public DefaultAttachmentHook(AttachmentRepository channelAttachments,
                                 ConversationAttachmentRepository conversationAttachments,
                                 StorageQuotaService quotas,
                                 @Value("${ichat.attachments.dir:./data/attachments}") String storageDir) {
        this.channelAttachments = channelAttachments;
        this.conversationAttachments = conversationAttachments;
        this.quotas = quotas;
        this.storageRoot = Path.of(storageDir).toAbsolutePath().normalize();
    }

    @Override
    @ReadOnly
    public Map<Long, List<AttachmentDto>> findForChannelMessages(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return Map.of();
        return channelAttachments.findByMessageIdInOrderByCreatedAtAsc(messageIds).stream()
                .collect(Collectors.groupingBy(
                        Attachment::messageId,
                        Collectors.mapping(AttachmentDto::from, Collectors.toList())));
    }

    @Override
    @ReadOnly
    public Map<Long, List<ConversationAttachmentDto>> findForConversationMessages(
            long conversationId, Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return Map.of();
        return conversationAttachments.findByConversationMessageIdInOrderByCreatedAtAsc(messageIds).stream()
                .collect(Collectors.groupingBy(
                        ConversationAttachment::conversationMessageId,
                        Collectors.mapping(a -> ConversationAttachmentDto.from(conversationId, a),
                                Collectors.toList())));
    }

    @Override
    public void deleteChannelFiles(Collection<String> storageKeys) {
        deleteFiles(storageKeys);
    }

    @Override
    public void deleteConversationFiles(Collection<String> storageKeys) {
        deleteFiles(storageKeys);
    }

    @Override
    public void releaseQuotaCredits(Map<Long, Long> bytesByUserId) {
        quotas.releaseAll(bytesByUserId);
    }

    private void deleteFiles(Collection<String> storageKeys) {
        if (storageKeys == null) return;
        for (var key : storageKeys) {
            if (key == null || key.isBlank()) continue;
            var p = storageRoot.resolve(key).normalize();
            if (!p.startsWith(storageRoot)) continue;
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // orphan sweep reconciles later
            }
        }
    }
}
