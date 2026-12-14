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

import ai.intellistream.chat.domain.Attachment;
import ai.intellistream.chat.domain.Message;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Collection;
import java.util.List;
import java.util.Optional;


public interface AttachmentRepository extends JpaRepository<Attachment, Long> {

    /**
     * Load an attachment under a {@code FOR UPDATE} row lock so concurrent file-manager deletes
     * serialize and only the first one sees {@code deletedAt == null} and credits the uploader's
     * storage quota. No {@code join fetch} so the lock stays on the attachment row.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select a from Attachment a where a.id = :id")
    Optional<Attachment> findByIdForUpdate(@org.springframework.data.repository.query.Param("id") Long id);

    /**
     * Take {@code FOR UPDATE} locks on every attachment of these messages and of their replies, in
     * id order, and return nothing useful — call it before reading the rows that a delete is about
     * to credit back. A file-manager delete locks the one attachment it tombstones, so a message
     * delete that reads its attachments without waiting for that lock can still see the row as
     * live and credit the same bytes a second time; so can a thread delete racing the delete of
     * one of its replies. Native, because {@code FOR UPDATE} cannot span the outer join the
     * fetching query below needs.
     */
    @org.springframework.data.jpa.repository.Query(value = """
            select a.id from attachments a
              join messages m on m.id = a.message_id
             where m.id in (:messageIds) or m.parent_id in (:messageIds)
             order by a.id
               for update of a
            """, nativeQuery = true)
    List<Long> lockByMessageIdsIncludingReplies(
            @org.springframework.data.repository.query.Param("messageIds") Collection<Long> messageIds);

    /**
     * Lock every attachment row in a channel in id order before {@code ChannelService.destroy}
     * reads live rows to credit storage quotas. Serializes against concurrent file-manager deletes
     * and message deletes.
     */
    @org.springframework.data.jpa.repository.Query(value = """
            select a.id from attachments a
              join messages m on m.id = a.message_id
             where m.channel_id = :channelId
             order by a.id
               for update of a
            """, nativeQuery = true)
    List<Long> lockByChannel(@org.springframework.data.repository.query.Param("channelId") Long channelId);

    List<Attachment> findByMessageOrderByCreatedAtAsc(Message message);

    List<Attachment> findByMessageInOrderByCreatedAtAsc(Collection<Message> messages);

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("delete from Attachment a where a.message.id in :messageIds")
    int deleteByMessageIdIn(@org.springframework.data.repository.query.Param("messageIds") Collection<Long> messageIds);

    /**
     * Every <b>live</b> attachment in a channel, with its message and that message's author loaded —
     * captured before channel deletion so the files can be reaped and their bytes credited back.
     *
     * <p>Returns rows rather than storage keys because the key alone is not enough any more: the
     * uploader and the size are recorded nowhere but here, and once the channel is deleted there is
     * no way to work out who to credit. The author is join-fetched because destroying a busy
     * channel would otherwise emit one query per attachment just to learn its owner.
     *
     * <p><b>{@code deletedAt is null} is load-bearing, not tidiness.</b> A tombstoned attachment has
     * already had its bytes reaped from disk and credited back to its uploader, at the moment the
     * uploader deleted it in the file manager ({@code UserFileService.delete} does both in the
     * tombstoning transaction). Including it here would credit the same bytes a second time, and
     * {@code user_storage} exposes only an atomic delta — so the account would end up reading as
     * having less used than it does, with nothing able to notice or repair it. The row itself still
     * disappears with the channel; it goes via the {@code messages} cascade, not via this query.
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from Attachment a
            join fetch a.message m
            join fetch m.author
            where m.channel = :channel and a.deletedAt is null
            """)
    List<Attachment> findLiveByChannelWithAuthor(ai.intellistream.chat.domain.Channel channel);

    /**
     * Attachments hanging off the given messages <b>or off any reply underneath them</b> — the set
     * a retention purge is about to destroy.
     *
     * <p>The reply half is not defensive: {@code messages.parent_id} is {@code on delete cascade},
     * so hard-deleting a thread parent takes its (already-removed) replies with it, and the purge
     * only ever sees the parents' ids. A query over the batch's own ids would leave every reply's
     * file on disk and every reply's bytes charged to its uploader forever. One level of expansion
     * is enough — a reply cannot itself be replied to (see {@code MessageService.replyInThread}).
     *
     * <p>The parent is reached through an explicit {@code left join} rather than a {@code m.parent.id}
     * path. A path dereference is the shorter spelling but leaves the null-parent case resting on
     * Hibernate choosing the FK column over an implicit inner join; if it ever chose the join, every
     * top-level message would drop out of the result and the first half of the predicate would
     * quietly stop matching anything.
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from Attachment a
            join fetch a.message m
            join fetch m.author
            left join m.parent p
            where m.id in :messageIds or p.id in :messageIds
            """)
    List<Attachment> findByMessageIdsIncludingReplies(
            @org.springframework.data.repository.query.Param("messageIds") Collection<Long> messageIds);

    /** Single-query download lookup: loads the carrying message and its channel in one round trip. */
    @org.springframework.data.jpa.repository.Query("""
            select a from Attachment a
            join fetch a.message m
            join fetch m.channel
            where a.id = :id
            """)
    java.util.Optional<Attachment> findByIdWithMessageAndChannel(
            @org.springframework.data.repository.query.Param("id") Long id);

    /** Every live attachment storage key — tombstoned rows have already had their files deleted. */
    @org.springframework.data.jpa.repository.Query("select a.storageKey from Attachment a where a.deletedAt is null")
    java.util.List<String> findAllStorageKeys();

    // ------------------------------------------------------------------ file manager (GET /files)

    /**
     * One page of the channel files uploaded by {@code owner}, newest first, optionally narrowed by
     * a filename pattern.
     *
     * <p>The uploader predicate is {@code m.author = :owner} and it is not optional — an attachment
     * has no uploader column of its own, so ownership is only ever expressible through the carrying
     * message. That also makes the query the authorization: there is no id from the client anywhere
     * in it, so it cannot return another account's row no matter what the request asked for.
     *
     * <p>Removed messages are deliberately included. Their files are still on disk and still charged
     * to the uploader until the retention purge runs, and a file manager that hid them would be
     * describing a smaller account than the quota does.
     *
     * <p>{@code escape '!'} because the pattern is built from user input: an unescaped {@code %} or
     * {@code _} would turn "report_2026.pdf" into a wildcard search. Backslash would be the usual
     * escape character but Postgres reads it inside string literals only when
     * {@code standard_conforming_strings} is off, so {@code !} avoids depending on a server setting.
     *
     * <p>Both fetch joins are to-one, so Hibernate applies the {@code Pageable} as a real SQL LIMIT
     * (the in-memory-pagination warning is about collection fetches, which this has none of).
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from Attachment a
            join fetch a.message m
            join fetch m.channel
            where m.author = :owner
              and lower(a.filename) like :pattern escape '!'
              and a.deletedAt is null
            order by a.createdAt desc, a.id desc
            """)
    List<Attachment> findUploadedBy(
            @org.springframework.data.repository.query.Param("owner") ai.intellistream.chat.domain.User owner,
            @org.springframework.data.repository.query.Param("pattern") String pattern,
            org.springframework.data.domain.Pageable pageable);

    /** Row count behind {@link #findUploadedBy}, for the file manager's paging footer. */
    @org.springframework.data.jpa.repository.Query("""
            select count(a) from Attachment a
            join a.message m
            where m.author = :owner
              and lower(a.filename) like :pattern escape '!'
              and a.deletedAt is null
            """)
    long countUploadedBy(
            @org.springframework.data.repository.query.Param("owner") ai.intellistream.chat.domain.User owner,
            @org.springframework.data.repository.query.Param("pattern") String pattern);

    /** Total bytes an account's channel uploads still occupy — the "you are storing N" line. */
    @org.springframework.data.jpa.repository.Query("""
            select coalesce(sum(a.sizeBytes), 0) from Attachment a
            join a.message m
            where m.author = :owner
              and a.deletedAt is null
            """)
    long sumBytesUploadedBy(
            @org.springframework.data.repository.query.Param("owner") ai.intellistream.chat.domain.User owner);

    // -------------------------------------------------- channel files (GET /channels/{id}/files)

    /**
     * One page of the files posted in a channel, newest first, optionally narrowed by a filename
     * pattern. Unlike {@link #findUploadedBy} this is a listing of <em>everybody's</em> files, so
     * the authorization is not in the query — the caller establishes read access to the channel
     * first ({@code ChannelService.requireMember}) and this only scopes.
     *
     * <p>Two {@code deletedAt is null} predicates, for two different reasons.
     * {@code a.deletedAt is null} drops attachments the uploader removed from the file manager:
     * the bytes are gone, so a row here would be a download link to nothing. {@code m.deletedAt is
     * null} drops files hanging off a message a moderator removed — those bytes still exist and
     * are still charged to their uploader, but a removed message is not readable and its file is
     * not downloadable ({@code AttachmentService.requireForDownload} refuses it), so listing it
     * would advertise content the workspace decided to take down.
     *
     * <p>The parent is fetch-joined because the "posted in" link has to anchor on a thread's
     * parent — the channel page's {@code ?m=} anchor rejects reply ids. Every fetch join here is
     * to-one, so Hibernate still applies the {@code Pageable} as a real SQL LIMIT.
     */
    @org.springframework.data.jpa.repository.Query("""
            select a from Attachment a
            join fetch a.message m
            join fetch m.author
            left join fetch m.parent
            where m.channel = :channel
              and m.deletedAt is null
              and a.deletedAt is null
              and lower(a.filename) like :pattern escape '!'
            order by a.createdAt desc, a.id desc
            """)
    List<Attachment> findLiveInChannel(
            @org.springframework.data.repository.query.Param("channel") ai.intellistream.chat.domain.Channel channel,
            @org.springframework.data.repository.query.Param("pattern") String pattern,
            org.springframework.data.domain.Pageable pageable);

    /** Row count behind {@link #findLiveInChannel}, for the count line and the pager. */
    @org.springframework.data.jpa.repository.Query("""
            select count(a) from Attachment a
            join a.message m
            where m.channel = :channel
              and m.deletedAt is null
              and a.deletedAt is null
              and lower(a.filename) like :pattern escape '!'
            """)
    long countLiveInChannel(
            @org.springframework.data.repository.query.Param("channel") ai.intellistream.chat.domain.Channel channel,
            @org.springframework.data.repository.query.Param("pattern") String pattern);
}
