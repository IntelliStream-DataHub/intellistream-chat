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
import ai.intellistream.chat.domain.Attachment;
import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.security.ResourceNotFoundException;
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
import java.text.Normalizer;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Singleton
public class AttachmentService {

    private static final int MAX_FILENAME = 255;

    private final AttachmentRepository attachmentRepository;
    private final MessageRepository messageRepository;
    private final ChannelService channelService;
    private final StorageQuotaService quotas;
    private final MessageService messageService;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Path storageRoot;

    public record UploadResult(Attachment attachment, Message message, List<String> mentionedUsernames) {}

    public AttachmentService(AttachmentRepository attachmentRepository,
                             MessageRepository messageRepository,
                             ChannelService channelService,
                             StorageQuotaService quotas,
                             MessageService messageService,
                             SynchronousTransactionManager<Connection> txManager,
                             @Value("${ichat.attachments.dir:./data/attachments}") String storageDir) {
        this.attachmentRepository = attachmentRepository;
        this.messageRepository = messageRepository;
        this.channelService = channelService;
        this.quotas = quotas;
        this.messageService = messageService;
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

    public UploadResult upload(Channel channel, User uploader,
                               String originalFilename, @Nullable String contentType,
                               long declaredSize, long maxBytes,
                               @Nullable String caption, InputStream in) throws IOException {
        try (in) {
            channelService.requireWriteAccess(channel, uploader);
            if (originalFilename == null || originalFilename.isBlank()) {
                throw new IllegalArgumentException("Filename required");
            }
            if (maxBytes >= 0 && declaredSize > maxBytes) {
                throw new UploadTooLargeException(maxBytes);
            }
            quotas.requireHeadroom(storageRoot);
            var allowance = quotas.allowanceFor(uploader, declaredSize, maxBytes);
            var safeName = sanitizeFilename(originalFilename);
            var safeType = (contentType == null || contentType.isBlank())
                    ? "application/octet-stream" : contentType;
            var captionText = caption == null ? "" : caption.trim();
            if (captionText.length() > 8000) {
                throw new IllegalArgumentException("Caption too long (max 8000 chars)");
            }

            long tenantId = channel.tenantId();
            var storageKey = tenantId + "/" + UUID.randomUUID();
            var target = storageRoot.resolve(storageKey).normalize();
            if (!target.startsWith(storageRoot)) {
                throw new IllegalStateException("Attachment path escaped storage root");
            }
            Files.createDirectories(target.getParent());

            // Stream outside any database transaction so slow uploads never pin a Hikari connection.
            var buffered = new BufferedInputStream(in, 64 * 1024);
            var resolvedType = AttachmentBytes.sniffContentType(buffered, safeType, safeName);
            long bytesWritten = AttachmentBytes.streamToFile(buffered, target, maxBytes, allowance);

            try {
                return txManager.executeWrite(status -> {
                    channelService.requireWriteAccess(channel, uploader);
                    TxCallbacks.afterRollback(status, () -> deleteQuietly(target));

                    Message message;
                    List<String> mentions;
                    if (captionText.isBlank()) {
                        message = messageRepository.save(
                                Message.createNew(tenantId, channel.id(), uploader.id(), "", null));
                        mentions = List.of();
                    } else {
                        var posted = messageService.postWithMentions(channel, uploader, captionText);
                        message = posted.message();
                        mentions = posted.mentionedUsernames();
                    }
                    var saved = attachmentRepository.save(
                            Attachment.createNew(tenantId, message.id(), safeName, resolvedType, bytesWritten, storageKey));
                    messageService.reindexAfterAttachmentChange(message, uploader.username(), status);
                    quotas.recordUpload(uploader, bytesWritten);
                    return new UploadResult(saved, message, mentions);
                });
            } catch (RuntimeException e) {
                deleteQuietly(target);
                throw e;
            }
        }
    }

    @ReadOnly
    public Attachment requireForDownload(Long attachmentId, User viewer) {
        var attachment = attachmentRepository.findByIdAndTenantId(attachmentId, viewer.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("Attachment not found: " + attachmentId));
        if (attachment.isDeleted()) {
            throw new ResourceNotFoundException("Attachment not found: " + attachmentId);
        }
        var message = messageRepository.findLiveByIdAndTenantId(attachment.messageId(), viewer.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("Attachment not found: " + attachmentId));
        var channel = channelService.requireById(viewer.tenantId(), message.channelId());
        channelService.requireMember(channel, viewer);
        return attachment;
    }

    public Path resolve(Attachment attachment) {
        var p = storageRoot.resolve(attachment.storageKey()).normalize();
        if (!p.startsWith(storageRoot)) {
            throw new IllegalStateException("Attachment path escaped storage root");
        }
        return p;
    }

    @ReadOnly
    public List<Attachment> findForMessage(long messageId) {
        return attachmentRepository.findByMessageIdOrderByCreatedAtAsc(messageId);
    }

    @ReadOnly
    public Map<Long, List<Attachment>> findForMessages(Collection<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return Map.of();
        }
        return attachmentRepository.findByMessageIdInOrderByCreatedAtAsc(messageIds).stream()
                .collect(Collectors.groupingBy(Attachment::messageId));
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

    public static String sanitizeFilename(@Nullable String name) {
        if (name == null) return "file";
        var normalised = Normalizer.normalize(name, Normalizer.Form.NFC).trim();
        var slash = Math.max(normalised.lastIndexOf('/'), normalised.lastIndexOf('\\'));
        var base = slash >= 0 ? normalised.substring(slash + 1) : normalised;
        var sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        var cleaned = sb.toString();
        if (cleaned.equals(".") || cleaned.equals("..") || cleaned.isEmpty()) {
            cleaned = "file";
        }
        if (cleaned.length() > MAX_FILENAME) {
            cleaned = cleaned.substring(0, MAX_FILENAME);
        }
        return cleaned;
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // orphan sweep reconciles later
        }
    }
}
