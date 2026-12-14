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

package ai.intellistream.chat.repository;

import ai.intellistream.chat.domain.ConversationAttachment;
import ai.intellistream.chat.domain.ConversationMessage;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Collection;
import java.util.List;
import java.util.Optional;


public interface ConversationAttachmentRepository extends JpaRepository<ConversationAttachment, Long> {

    /**
     * Load a conversation attachment under a {@code FOR UPDATE} row lock so concurrent file-manager
     * deletes serialize and only the first one sees {@code deletedAt == null} and credits the
     * uploader's storage quota. No {@code join fetch} so the lock stays on the attachment row.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select a from ConversationAttachment a where a.id = :id")
    Optional<ConversationAttachment> findByIdForUpdate(@org.springframework.data.repository.query.Param("id") Long id);

    /**
     * Lock every attachment of the given conversation messages in id order before reading live
     * rows to credit storage quotas. Serializes DM deletes against concurrent file-manager deletes
     * and reply deletes.
     */
    @org.springframework.data.jpa.repository.Query(value = """
            select a.id from conversation_attachments a
             where a.conversation_message_id in (:messageIds)
             order by a.id
               for update of a
            """, nativeQuery = true)
    List<Long> lockByMessageIds(
            @org.springframework.data.repository.query.Param("messageIds") Collection<Long> messageIds);

    /** Same join-fetch reasoning as the batch variant below. */
    @org.springframework.data.jpa.repository.Query("""
            select a from ConversationAttachment a
            join fetch a.message m
            join fetch m.conversation
            where a.message = :message
              and a.deletedAt is null
            order by a.createdAt asc
            """)
    List<ConversationAttachment> findByMessageOrderByCreatedAtAsc(
            @org.springframework.data.repository.query.Param("message") ConversationMessage message);

    /**
     * Page-render fetch. The message and its conversation are join-fetched because
     * {@code ConversationAttachmentDto.from} builds the download URL from
     * {@code attachment.message.conversation.id}, and open-in-view is off — with a derived query
     * the message comes back as a proxy, the DTO is built after the transaction has closed, and
     * dereferencing it throws LazyInitializationException. That failure is invisible until a
     * conversation actually has an attachment in it, which is why it surfaced as "this one
     * conversation 500s" rather than as anything to do with attachments.
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from ConversationAttachment a
            join fetch a.message m
            join fetch m.conversation
            where a.message in :messages
              and a.deletedAt is null
            order by a.createdAt asc
            """)
    List<ConversationAttachment> findByMessageInOrderByCreatedAtAsc(
            @org.springframework.data.repository.query.Param("messages")
            Collection<ConversationMessage> messages);

    /**
     * A message's attachments with their uploader loaded — captured before a delete so the files
     * can be reaped and their bytes credited back. Rows, not storage keys: the key names the file
     * but says nothing about who is being charged for it or how much, and the delete cascade takes
     * that away with the row.
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from ConversationAttachment a
            join fetch a.message m
            join fetch m.author
            where m.id = :messageId
            """)
    List<ConversationAttachment> findByMessageIdWithAuthor(Long messageId);

    /** Batch counterpart of {@link #findByMessageIdWithAuthor} for deleting a thread parent + replies. */
    @org.springframework.data.jpa.repository.Query("""
            select a from ConversationAttachment a
            join fetch a.message m
            join fetch m.author
            where m.id in :messageIds
            """)
    List<ConversationAttachment> findByMessageIdsWithAuthor(
            @org.springframework.data.repository.query.Param("messageIds") Collection<Long> messageIds);

    /** Single-query download lookup: loads the carrying message and its conversation in one round trip. */
    @org.springframework.data.jpa.repository.Query("""
            select a from ConversationAttachment a
            join fetch a.message m
            join fetch m.conversation
            where a.id = :id
            """)
    java.util.Optional<ConversationAttachment> findByIdWithMessageAndConversation(
            @org.springframework.data.repository.query.Param("id") Long id);

    /** Every live DM attachment storage key — tombstoned rows have already had their files deleted. */
    @org.springframework.data.jpa.repository.Query("select a.storageKey from ConversationAttachment a where a.deletedAt is null")
    java.util.List<String> findAllStorageKeys();

    // ------------------------------------------------------------------ file manager (GET /files)

    /**
     * The DM half of {@code AttachmentRepository.findUploadedBy} — one page of the conversation
     * files uploaded by {@code owner}, newest first, optionally narrowed by a filename pattern.
     * Same reasoning throughout: ownership is only expressible through the carrying message, so the
     * predicate on it <em>is</em> the authorization, and no client-supplied id appears in the query.
     *
     * <p>Needs {@code ix_conv_messages_author} (V5) to stay off a sequential scan of every DM in the
     * workspace.
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from ConversationAttachment a
            join fetch a.message m
            join fetch m.conversation
            where m.author = :owner
              and lower(a.filename) like :pattern escape '!'
              and a.deletedAt is null
            order by a.createdAt desc, a.id desc
            """)
    List<ConversationAttachment> findUploadedBy(
            @org.springframework.data.repository.query.Param("owner") ai.intellistream.chat.domain.User owner,
            @org.springframework.data.repository.query.Param("pattern") String pattern,
            org.springframework.data.domain.Pageable pageable);

    /** Row count behind {@link #findUploadedBy}, for the file manager's paging footer. */
    @org.springframework.data.jpa.repository.Query("""
            select count(a) from ConversationAttachment a
            join a.message m
            where m.author = :owner
              and lower(a.filename) like :pattern escape '!'
              and a.deletedAt is null
            """)
    long countUploadedBy(
            @org.springframework.data.repository.query.Param("owner") ai.intellistream.chat.domain.User owner,
            @org.springframework.data.repository.query.Param("pattern") String pattern);

    /** Total bytes an account's DM uploads still occupy — the "you are storing N" line. */
    @org.springframework.data.jpa.repository.Query("""
            select coalesce(sum(a.sizeBytes), 0) from ConversationAttachment a
            join a.message m
            where m.author = :owner
              and a.deletedAt is null
            """)
    long sumBytesUploadedBy(
            @org.springframework.data.repository.query.Param("owner") ai.intellistream.chat.domain.User owner);
}
