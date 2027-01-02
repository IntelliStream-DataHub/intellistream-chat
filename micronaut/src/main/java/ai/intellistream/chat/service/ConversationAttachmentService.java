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

import ai.intellistream.chat.attachments.AttachmentBytes;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationAttachment;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.security.UploadTooLargeException;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.stream.Collectors;

@Singleton
public class ConversationAttachmentService {

    private final ConversationAttachmentRepository repo;
    private final ConversationMessageRepository messages;
    private final ConversationService conversations;
    private final StorageQuotaService quotas;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Path storageRoot;

    public record UploadResult(ConversationAttachment attachment, ConversationMessage message) {}

    public ConversationAttachmentService(ConversationAttachmentRepository repo,
                                         ConversationMessageRepository messages,
                                         ConversationService conversations,
                                         StorageQuotaService quotas,
                                         SynchronousTransactionManager<Connection> txManager,
                                         @Value("${ichat.attachments.dir:./data/attachments}") String storageDir) {
        this.repo = repo;
        this.messages = messages;
        this.conversations = conversations;
        this.quotas = quotas;
        this.txManager = txManager;
        this.storageRoot = Path.of(storageDir).toAbsolutePath().normalize();
    }

    @PostConstruct
    void ensureStorage() throws IOException {
        Files.createDirectories(storageRoot);
    }

    public Path storageRoot() {
        return storageRoot;
    }

    public UploadResult upload(Conversation conversation, User uploader,
                               String originalFilename, @Nullable String contentType,
                               long declaredSize, long maxBytes, @Nullable String caption,
                               InputStream in) throws IOException {
        try (in) {
            conversations.requireMember(conversation, uploader);
            if (originalFilename == null || originalFilename.isBlank()) {
                throw new IllegalArgumentException("Filename required");
            }
            if (maxBytes >= 0 && declaredSize > maxBytes) {
                throw new UploadTooLargeException(maxBytes);
            }
            quotas.requireHeadroom(storageRoot);
            var allowance = quotas.allowanceFor(uploader, declaredSize, maxBytes);
            var safeName = AttachmentService.sanitizeFilename(originalFilename);
            var safeType = (contentType == null || contentType.isBlank())
                    ? "application/octet-stream" : contentType;
            var captionText = caption == null ? "" : caption.trim();
            if (captionText.length() > 8000) {
                throw new IllegalArgumentException("Caption too long (max 8000 chars)");
            }

            long tenantId = conversation.tenantId();
            var storageKey = tenantId + "/" + UUID.randomUUID();
            var target = storageRoot.resolve(storageKey).normalize();
            if (!target.startsWith(storageRoot)) {
                throw new IllegalStateException("Attachment path escaped storage root");
            }
            Files.createDirectories(target.getParent());

            var buffered = new BufferedInputStream(in, 64 * 1024);
            var resolvedType = AttachmentBytes.sniffContentType(buffered, safeType, safeName);
            long bytesWritten = AttachmentBytes.streamToFile(buffered, target, maxBytes, allowance);

            try {
                return txManager.executeWrite(status -> {
                    conversations.requireMember(conversation, uploader);
                    TxCallbacks.afterRollback(status, () -> deleteQuietly(target));

                    ConversationMessage savedMessage = captionText.isEmpty()
                            ? messages.save(ConversationMessage.createNew(tenantId, conversation.id(), uploader.id(), "", null))
                            : conversations.post(conversation, uploader, captionText);
                    var saved = repo.save(ConversationAttachment.createNew(
                            tenantId, savedMessage.id(), safeName, resolvedType, bytesWritten, storageKey));
                    conversations.reindexAfterAttachmentChange(savedMessage, uploader.username(), status);
                    quotas.recordUpload(uploader, bytesWritten);
                    return new UploadResult(saved, savedMessage);
                });
            } catch (RuntimeException e) {
                deleteQuietly(target);
                throw e;
            }
        }
    }

    @ReadOnly
    public ConversationAttachment requireForDownload(Long conversationId, Long attachmentId, User viewer) {
        var attachment = repo.findByIdAndTenantId(attachmentId, viewer.tenantId())
                .orElseThrow(NoSuchElementException::new);
        if (attachment.isDeleted()) {
            throw new NoSuchElementException();
        }
        var message = messages.findByIdAndTenantId(attachment.conversationMessageId(), viewer.tenantId())
                .orElseThrow(NoSuchElementException::new);
        if (!conversationId.equals(message.conversationId())) {
            throw new NoSuchElementException();
        }
        var conv = conversations.requireById(viewer.tenantId(), conversationId);
        if (!conversations.isMember(conv, viewer)) {
            throw new NoSuchElementException();
        }
        return attachment;
    }

    public Path resolve(ConversationAttachment attachment) {
        var p = storageRoot.resolve(attachment.storageKey()).normalize();
        if (!p.startsWith(storageRoot)) {
            throw new IllegalStateException("Attachment path escaped storage root");
        }
        return p;
    }

    @ReadOnly
    public List<ConversationAttachment> findForMessage(long messageId) {
        return repo.findByConversationMessageIdOrderByCreatedAtAsc(messageId);
    }

    @ReadOnly
    public Map<Long, List<ConversationAttachment>> findForMessages(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return Map.of();
        return repo.findByConversationMessageIdInOrderByCreatedAtAsc(messageIds).stream()
                .collect(Collectors.groupingBy(ConversationAttachment::conversationMessageId));
    }

    public void deleteFiles(@Nullable Collection<String> storageKeys) {
        if (storageKeys == null) return;
        for (var key : storageKeys) {
            if (key == null || key.isBlank()) continue;
            var p = storageRoot.resolve(key).normalize();
            if (!p.startsWith(storageRoot)) continue;
            deleteQuietly(p);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // orphan sweep reconciles later
        }
    }
}
