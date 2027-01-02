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

import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserChannelFileRow;
import ai.intellistream.chat.repository.UserConversationFileRow;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.web.dto.UserFileDto;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Per-user file manager behind {@code /api/files} and {@code GET /files}.
 */
@Singleton
public class UserFileService {

    public static final int PAGE_SIZE = 50;
    public static final int MAX_ROWS = 1000;

    private final AttachmentRepository channelFiles;
    private final ConversationAttachmentRepository conversationFiles;
    private final MessageRepository messages;
    private final ConversationMessageRepository conversationMessages;
    private final ConversationMemberRepository conversationMembers;
    private final MessageService messageService;
    private final ConversationService conversationService;
    private final AttachmentService channelAttachments;
    private final ConversationAttachmentService conversationAttachments;
    private final StorageQuotaService quotas;
    private final SynchronousTransactionManager<Connection> txManager;

    public UserFileService(AttachmentRepository channelFiles,
                           ConversationAttachmentRepository conversationFiles,
                           MessageRepository messages,
                           ConversationMessageRepository conversationMessages,
                           ConversationMemberRepository conversationMembers,
                           MessageService messageService,
                           ConversationService conversationService,
                           AttachmentService channelAttachments,
                           ConversationAttachmentService conversationAttachments,
                           StorageQuotaService quotas,
                           SynchronousTransactionManager<Connection> txManager) {
        this.channelFiles = channelFiles;
        this.conversationFiles = conversationFiles;
        this.messages = messages;
        this.conversationMessages = conversationMessages;
        this.conversationMembers = conversationMembers;
        this.messageService = messageService;
        this.conversationService = conversationService;
        this.channelAttachments = channelAttachments;
        this.conversationAttachments = conversationAttachments;
        this.quotas = quotas;
        this.txManager = txManager;
    }

    public enum Scope {
        CHANNEL, CONVERSATION;

        public static Scope parse(@Nullable String raw) {
            if (raw != null) {
                for (var s : values()) {
                    if (s.name().equalsIgnoreCase(raw)) return s;
                }
            }
            throw new ResourceNotFoundException("Unknown file scope: " + raw);
        }

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    @Serdeable
    public record FilePage(List<UserFileDto> files, long total, long totalBytes,
                           long quotaUsedBytes, long quotaBytes,
                           int page, int pageSize, boolean hasMore) {}

    public record DeletedFile(Scope scope, Long attachmentId, String filename, long bytesFreed,
                              Long messageId, @Nullable Long channelId, @Nullable Long parentMessageId,
                              @Nullable Long conversationId) {}

    public static class FileDeleteRefusedException extends RuntimeException {
        public FileDeleteRefusedException(String message) {
            super(message);
        }
    }

    @ReadOnly
    public FilePage list(User owner, @Nullable String query, int page) {
        var pattern = likePattern(query);
        int safePage = Math.max(0, page);
        long offsetLong = (long) safePage * PAGE_SIZE;
        var usage = quotas.usageFor(owner);
        if (offsetLong >= MAX_ROWS) {
            return new FilePage(List.of(),
                    channelFiles.countUploadedBy(owner.id(), pattern)
                            + conversationFiles.countUploadedBy(owner.id(), pattern),
                    totalBytes(owner), usage.bytesUsed(), usage.effectiveQuotaBytes(),
                    safePage, PAGE_SIZE, false);
        }
        int offset = (int) offsetLong;
        int take = Math.min(offset + PAGE_SIZE, MAX_ROWS);
        var channelRows = channelFiles.findUploadedBy(owner.id(), pattern, take);
        var conversationRows = conversationFiles.findUploadedBy(owner.id(), pattern, take);

        record Entry(Instant createdAt, long id,
                     @Nullable UserChannelFileRow ch, @Nullable UserConversationFileRow conv) {}
        var entries = new ArrayList<Entry>(channelRows.size() + conversationRows.size());
        for (var r : channelRows) entries.add(new Entry(r.createdAt(), r.id(), r, null));
        for (var r : conversationRows) entries.add(new Entry(r.createdAt(), r.id(), null, r));
        entries.sort(Comparator.comparing(Entry::createdAt).reversed()
                .thenComparing(Comparator.comparingLong(Entry::id).reversed()));

        int from = Math.min(offset, entries.size());
        int to = Math.min(offset + PAGE_SIZE, entries.size());
        var pageEntries = entries.subList(from, to);

        var pageChannelRows = new ArrayList<UserChannelFileRow>();
        var pageConvRows = new ArrayList<UserConversationFileRow>();
        for (var e : pageEntries) {
            if (e.ch() != null) pageChannelRows.add(e.ch());
            else if (e.conv() != null) pageConvRows.add(e.conv());
        }
        var chDtos = toChannelDtos(pageChannelRows);
        var convDtos = toConversationDtos(owner, pageConvRows);
        int chIdx = 0;
        int convIdx = 0;
        var slice = new ArrayList<UserFileDto>(pageEntries.size());
        for (var e : pageEntries) {
            slice.add(e.ch() != null ? chDtos.get(chIdx++) : convDtos.get(convIdx++));
        }

        long chTotal = channelRows.size() < take
                ? channelRows.size()
                : channelFiles.countUploadedBy(owner.id(), pattern);
        long convTotal = conversationRows.size() < take
                ? conversationRows.size()
                : conversationFiles.countUploadedBy(owner.id(), pattern);
        long total = chTotal + convTotal;
        return new FilePage(List.copyOf(slice), total, totalBytes(owner),
                usage.bytesUsed(), usage.effectiveQuotaBytes(), safePage, PAGE_SIZE,
                offset + PAGE_SIZE < Math.min(total, MAX_ROWS));
    }

    @ReadOnly
    public long totalBytes(User owner) {
        return channelFiles.sumBytesUploadedBy(owner.id())
                + conversationFiles.sumBytesUploadedBy(owner.id());
    }

    /**
     * Tombstones an attachment uploaded by {@code owner}, credits storage quota, reindexes the
     * parent message, and deletes the file from disk after commit.
     *
     * <p>Lock hierarchy: locks {@code attachments(id)} (or {@code conversation_attachments(id)}) and
     * then {@code user_storage(user_id)} without ever locking {@code channels} or {@code messages},
     * remaining strictly consistent with the global {@code channels -> messages(id ASC) ->
     * attachments(id ASC) -> user_storage(user_id ASC)} order.
     */
    public DeletedFile delete(User owner, Scope scope, Long attachmentId) {
        return txManager.executeWrite(status -> scope == Scope.CHANNEL
                ? deleteChannelFile(owner, attachmentId, status)
                : deleteConversationFile(owner, attachmentId, status));
    }

    private DeletedFile deleteChannelFile(User owner, Long attachmentId,
                                          io.micronaut.transaction.TransactionStatus<Connection> status) {
        var attachment = channelFiles.findByIdAndTenantIdForUpdate(attachmentId, owner.tenantId())
                .orElseThrow(UserFileService::notYours);
        var message = messages.findByIdAndTenantIdIncludingDeleted(attachment.messageId(), owner.tenantId())
                .orElseThrow(UserFileService::notYours);
        requireOwner(owner, message.authorId());
        if (attachment.isDeleted()) throw notYours();

        var block = blockReasonFor(message.deletedAt());
        if (block != null) {
            throw new FileDeleteRefusedException(block);
        }

        long updated = channelFiles.tombstone(attachmentId, Instant.now(), owner.id(), owner.username());
        if (updated == 0) throw notYours();

        quotas.release(owner.id(), attachment.sizeBytes());
        messageService.reindexAfterAttachmentChange(message, owner.username(), status);
        String storageKey = attachment.storageKey();
        TxCallbacks.afterCommit(status, () -> channelAttachments.deleteFiles(List.of(storageKey)));

        return new DeletedFile(Scope.CHANNEL, attachmentId, attachment.filename(), attachment.sizeBytes(),
                message.id(), message.channelId(), message.parentId(), null);
    }

    private DeletedFile deleteConversationFile(User owner, Long attachmentId,
                                               io.micronaut.transaction.TransactionStatus<Connection> status) {
        var attachment = conversationFiles.findByIdAndTenantIdForUpdate(attachmentId, owner.tenantId())
                .orElseThrow(UserFileService::notYours);
        var message = conversationMessages.findByIdAndTenantId(attachment.conversationMessageId(), owner.tenantId())
                .orElseThrow(UserFileService::notYours);
        requireOwner(owner, message.authorId());
        if (attachment.isDeleted()) throw notYours();

        long updated = conversationFiles.tombstone(attachmentId, Instant.now(), owner.id(), owner.username());
        if (updated == 0) throw notYours();

        quotas.release(owner.id(), attachment.sizeBytes());
        conversationService.reindexAfterAttachmentChange(message, owner.username(), status);
        String storageKey = attachment.storageKey();
        TxCallbacks.afterCommit(status, () -> conversationAttachments.deleteFiles(List.of(storageKey)));

        return new DeletedFile(Scope.CONVERSATION, attachmentId, attachment.filename(), attachment.sizeBytes(),
                message.id(), null, message.parentId(), message.conversationId());
    }

    private List<UserFileDto> toChannelDtos(List<UserChannelFileRow> rows) {
        if (rows.isEmpty()) return List.of();
        var out = new ArrayList<UserFileDto>(rows.size());
        for (var r : rows) {
            var block = blockReasonFor(r.messageDeletedAt());
            var anchorId = r.parentId() == null ? r.messageId() : r.parentId();
            out.add(new UserFileDto(
                    Scope.CHANNEL.wire(), r.id(), r.filename(), r.contentType(),
                    r.sizeBytes(), r.createdAt(),
                    "/api/attachments/" + r.id() + "/download",
                    "#" + r.channelName(),
                    "/channels/" + r.channelId() + "?m=" + anchorId,
                    "channel",
                    block == null, block));
        }
        return out;
    }

    private List<UserFileDto> toConversationDtos(User owner, List<UserConversationFileRow> rows) {
        if (rows.isEmpty()) return List.of();
        var directIds = rows.stream()
                .filter(r -> r.conversationType() == ConversationType.DIRECT)
                .map(UserConversationFileRow::conversationId)
                .distinct()
                .toList();
        Map<Long, String> counterparts = new HashMap<>();
        if (!directIds.isEmpty()) {
            for (var row : conversationMembers.findCounterparts(directIds, owner.id())) {
                var label = row.displayName() != null && !row.displayName().isBlank()
                        ? row.displayName() : row.username();
                counterparts.putIfAbsent(row.conversationId(), label);
            }
        }
        var out = new ArrayList<UserFileDto>(rows.size());
        for (var r : rows) {
            boolean direct = r.conversationType() == ConversationType.DIRECT;
            var label = direct
                    ? counterparts.getOrDefault(r.conversationId(), "Direct message")
                    : (r.conversationTitle() == null ? "Group message" : r.conversationTitle());
            out.add(new UserFileDto(
                    Scope.CONVERSATION.wire(), r.id(), r.filename(), r.contentType(),
                    r.sizeBytes(), r.createdAt(),
                    "/api/conversations/" + r.conversationId() + "/attachments/" + r.id() + "/download",
                    label,
                    "/conversations/" + r.conversationId(),
                    direct ? "direct" : "group",
                    true, null));
        }
        return out;
    }

    private static @Nullable String blockReasonFor(@Nullable Instant messageDeletedAt) {
        if (messageDeletedAt != null) {
            return "The message holding this file was removed by a moderator. That removal is "
                    + "reversible, so the file is kept — and still counted against your storage — "
                    + "until the retention window expires and the purge deletes it for good.";
        }
        return null;
    }

    private static void requireOwner(User owner, @Nullable Long authorId) {
        if (authorId == null || owner.id() == null || !owner.id().equals(authorId)) {
            throw notYours();
        }
    }

    private static ResourceNotFoundException notYours() {
        return new ResourceNotFoundException("File not found");
    }

    public static String likePattern(@Nullable String query) {
        if (query == null || query.isBlank()) return "%";
        var trimmed = query.trim().toLowerCase(Locale.ROOT);
        var escaped = new StringBuilder(trimmed.length() + 8);
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '%' || c == '_' || c == '!') escaped.append('!');
            escaped.append(c);
        }
        return "%" + escaped + "%";
    }
}
