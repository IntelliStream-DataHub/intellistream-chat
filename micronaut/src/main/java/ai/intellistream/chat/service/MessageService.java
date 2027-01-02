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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.metrics.WritePathMetrics;
import ai.intellistream.chat.repository.AttachmentCreditRow;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.MessageMentionRepository;
import ai.intellistream.chat.repository.MessageReactionRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Channel message persistence (both synchronous durable writes and high-throughput write-behind
 * batching), keyset pagination, pinning, threading, edits, and serialized hard deletes.
 */
@Singleton
public class MessageService {

    private static final int DEFAULT_PAGE_SIZE = 50;

    public record Posted(Message message, List<String> mentionedUsernames, Durability durability) {
        public void whenDurable(Runnable action) {
            durability.whenDurable(action);
        }

        public void whenFailed(Runnable action) {
            durability.whenFailed(action);
        }
    }

    public record DeletedMessage(Long id, Long channelId, @Nullable Long parentId) {}

    private final MessageRepository messageRepository;
    private final AttachmentRepository attachmentRepository;
    private final MessageReactionRepository reactionRepository;
    private final MessageMentionRepository mentionRepository;
    private final ChannelService channelService;
    private final MentionService mentionService;
    private final MessageWriteBehind writeBehind;
    private final MessageIndexHook messageIndex;
    private final AttachmentHook attachmentHook;
    private final SynchronousTransactionManager<Connection> txManager;
    private final @Nullable WritePathMetrics metrics;

    public MessageService(MessageRepository messageRepository,
                          AttachmentRepository attachmentRepository,
                          MessageReactionRepository reactionRepository,
                          MessageMentionRepository mentionRepository,
                          ChannelService channelService,
                          MentionService mentionService,
                          MessageWriteBehind writeBehind,
                          @Nullable MessageIndexHook messageIndex,
                          @Nullable AttachmentHook attachmentHook,
                          SynchronousTransactionManager<Connection> txManager) {
        this(messageRepository, attachmentRepository, reactionRepository, mentionRepository,
                channelService, mentionService, writeBehind, messageIndex, attachmentHook, txManager, null);
    }

    @Inject
    public MessageService(MessageRepository messageRepository,
                          AttachmentRepository attachmentRepository,
                          MessageReactionRepository reactionRepository,
                          MessageMentionRepository mentionRepository,
                          ChannelService channelService,
                          MentionService mentionService,
                          MessageWriteBehind writeBehind,
                          @Nullable MessageIndexHook messageIndex,
                          @Nullable AttachmentHook attachmentHook,
                          SynchronousTransactionManager<Connection> txManager,
                          @Nullable WritePathMetrics metrics) {
        this.messageRepository = messageRepository;
        this.attachmentRepository = attachmentRepository;
        this.reactionRepository = reactionRepository;
        this.mentionRepository = mentionRepository;
        this.channelService = channelService;
        this.mentionService = mentionService;
        this.writeBehind = writeBehind;
        this.messageIndex = messageIndex != null ? messageIndex : MessageIndexHook.NOOP;
        this.attachmentHook = attachmentHook != null ? attachmentHook : AttachmentHook.NOOP;
        this.txManager = txManager;
        this.metrics = metrics;
    }

    public Message post(Channel channel, User author, String body) {
        return postWithMentions(channel, author, body).message();
    }

    public Posted postWithMentions(Channel channel, User author, String body) {
        validate(body);
        return postPersistent(channel, author, body.trim());
    }

    public Posted postBuffered(Channel channel, User author, String body) {
        return postBuffered(channel, author, body, null);
    }

    public Posted postBuffered(Channel channel, User author, String body,
                               @Nullable Function<Message, Runnable> onDurableFactory) {
        validate(body);
        var lap = metrics != null ? metrics.lap() : null;
        channelService.requireWriteAccessCached(channel, author);
        if (lap != null) lap.mark(metrics.accessCheck);
        String trimmed = body.trim();
        if (writeBehind.isEnabled() && trimmed.indexOf('@') < 0) {
            var batched = postBatched(channel, author, trimmed, onDurableFactory, lap);
            if (batched != null) {
                return batched;
            }
        }
        var posted = postPersistentInternal(channel, author, trimmed, false);
        if (onDurableFactory != null) {
            posted.durability().whenDurable(onDurableFactory.apply(posted.message()));
        }
        return posted;
    }

    private @Nullable Posted postBatched(Channel channel, User author, String body,
                                         @Nullable Function<Message, Runnable> onDurableFactory,
                                         WritePathMetrics.@Nullable Lap lap) {
        long id = writeBehind.nextMessageId();
        Instant createdAt = Instant.now();
        long tenantId = channel.tenantId();
        var entity = Message.preAssigned(id, tenantId, channel.id(), author.id(), body, createdAt);
        var durability = new Durability();
        if (onDurableFactory != null) {
            durability.whenDurable(onDurableFactory.apply(entity));
        }
        boolean accepted = writeBehind.enqueue(new MessageWriteBehind.PendingMessage(
                id, tenantId, channel.id(), author.id(), author.username(), body, createdAt, null, durability));
        if (lap != null) lap.mark(metrics.enqueue);
        if (!accepted) {
            return null;
        }
        return new Posted(entity, List.of(), durability);
    }

    public Posted postPersistent(Channel channel, User author, String body) {
        return postPersistentInternal(channel, author, body, true);
    }

    private Posted postPersistentInternal(Channel channel, User author, String body, boolean checkAccess) {
        return txManager.executeWrite(status -> {
            var lap = metrics != null ? metrics.lap() : null;
            if (checkAccess) {
                channelService.requireWriteAccessCached(channel, author);
                if (lap != null) lap.mark(metrics.accessCheck);
            }
            long tenantId = channel.tenantId();
            var saved = messageRepository.save(Message.createNew(tenantId, channel.id(), author.id(), body, null));
            if (lap != null) lap.mark(metrics.insert);
            var mentioned = mentionService.syncMentions(saved.id(), channel, author.id(), saved.bodyMarkdown(), true);
            if (lap != null) lap.mark(metrics.mentionSync);
            long msgId = saved.id();
            long chId = channel.id();
            String username = author.username();
            String bodyMd = saved.bodyMarkdown();
            TxCallbacks.afterCommit(status, () -> {
                var idxLap = metrics != null ? metrics.lap() : null;
                messageIndex.indexChannelMessage(msgId, tenantId, chId, username, bodyMd, List.of());
                if (idxLap != null) idxLap.mark(metrics.index);
            });
            return new Posted(saved, mentioned, Durability.alreadyCommitted());
        });
    }

    @ReadOnly
    public List<Message> recent(Channel channel, User viewer, int limit) {
        channelService.requireMember(channel, viewer);
        int capped = Math.min(Math.max(limit, 1), DEFAULT_PAGE_SIZE);
        var rows = new ArrayList<>(messageRepository.findRecentTopLevel(channel.id(), capped));
        rows.sort(Comparator.comparing(Message::createdAt).thenComparing(Message::id));
        return rows;
    }

    @ReadOnly
    public List<Message> before(Channel channel, User viewer, Instant before, int limit) {
        channelService.requireMember(channel, viewer);
        int capped = Math.min(Math.max(limit, 1), DEFAULT_PAGE_SIZE);
        var rows = new ArrayList<>(messageRepository.findTopLevelBeforeTimestamp(channel.id(), before, capped));
        rows.sort(Comparator.comparing(Message::createdAt).thenComparing(Message::id));
        return rows;
    }

    @ReadOnly
    public List<Message> after(Channel channel, User viewer, Instant after, int limit) {
        channelService.requireMember(channel, viewer);
        int capped = Math.min(Math.max(limit, 1), DEFAULT_PAGE_SIZE);
        return messageRepository.findTopLevelAfterTimestamp(channel.id(), after, capped);
    }

    @ReadOnly
    public List<Message> around(Channel channel, User viewer, Long anchorId, int radius) {
        channelService.requireMember(channel, viewer);
        var anchor = messageRepository.findLiveById(anchorId)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + anchorId));
        if (!anchor.channelId().equals(channel.id())) {
            throw new ResourceNotFoundException("Message not found: " + anchorId);
        }
        if (anchor.isThreadReply()) {
            throw new IllegalArgumentException("Anchor message is a thread reply; open the thread instead");
        }
        int capped = Math.min(Math.max(radius, 1), DEFAULT_PAGE_SIZE);
        var beforeRows = new ArrayList<>(messageRepository.findTopLevelBefore(
                channel.id(), anchor.createdAt(), anchor.id(), capped));
        var afterRows = messageRepository.findTopLevelAfter(
                channel.id(), anchor.createdAt(), anchor.id(), capped);
        beforeRows.sort(Comparator.comparing(Message::createdAt).thenComparing(Message::id));
        var combined = new ArrayList<Message>(beforeRows.size() + 1 + afterRows.size());
        combined.addAll(beforeRows);
        combined.add(anchor);
        combined.addAll(afterRows);
        return combined;
    }

    public Message pin(Long messageId, User actor) {
        return txManager.executeWrite(status -> {
            var message = requireById(messageId);
            var channel = channelService.requireById(message.channelId());
            channelService.requireWriteAccess(channel, actor);
            if (message.isThreadReply()) {
                throw new PublicBadRequestException(
                        "Thread replies can't be pinned — pin the message that starts the thread.");
            }
            messageRepository.updatePin(message.id(), Instant.now(), actor.id());
            return requireById(message.id());
        });
    }

    public Message unpin(Long messageId, User actor) {
        return txManager.executeWrite(status -> {
            var message = requireById(messageId);
            var channel = channelService.requireById(message.channelId());
            channelService.requireWriteAccess(channel, actor);
            messageRepository.updatePin(message.id(), null, null);
            return requireById(message.id());
        });
    }

    @ReadOnly
    public List<Message> pinned(Channel channel, User viewer) {
        channelService.requireMember(channel, viewer);
        return messageRepository.findLivePinned(channel.id());
    }

    @ReadOnly
    public long pinnedCount(Channel channel, User viewer) {
        channelService.requireMember(channel, viewer);
        return messageRepository.countLivePinned(channel.id());
    }

    @ReadOnly
    public long pinnedCount(Channel channel) {
        return messageRepository.countLivePinned(channel.id());
    }

    /**
     * Posts a reply under a top-level channel message.
     *
     * <p>Security invariant: resolves {@code parentId} strictly within {@code author.tenantId()} and
     * enforces channel write access <em>before</em> validating {@code parent.isThreadReply()} so
     * callers cannot probe cross-tenant or private-channel message IDs via a 400 vs 403/404 oracle.
     */
    public Message replyInThread(Long parentId, User author, String body) {
        validate(body);
        String trimmed = body.trim();
        return txManager.executeWrite(status -> {
            var parent = messageRepository.findLiveByIdAndTenantId(parentId, author.tenantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + parentId));
            var channel = channelService.requireById(author.tenantId(), parent.channelId());
            channelService.requireWriteAccess(channel, author);
            if (parent.isThreadReply()) {
                throw new IllegalArgumentException("Cannot reply to a thread reply — reply to its parent instead");
            }
            long tenantId = channel.tenantId();
            var saved = messageRepository.save(Message.createNew(tenantId, channel.id(), author.id(), trimmed, parent.id()));
            mentionService.syncMentions(saved.id(), channel, author.id(), saved.bodyMarkdown(), true);
            long msgId = saved.id();
            long chId = channel.id();
            String username = author.username();
            String bodyMd = saved.bodyMarkdown();
            TxCallbacks.afterCommit(status, () ->
                    messageIndex.indexChannelMessage(msgId, tenantId, chId, username, bodyMd, List.of()));
            return saved;
        });
    }

    @ReadOnly
    public List<String> threadParticipants(Message parent, @Nullable User excluding) {
        var rows = messageRepository.findThreadParticipants(parent.id());
        if (rows.isEmpty()) return List.of();
        var byId = new LinkedHashMap<Long, String>(rows.size());
        for (var row : rows) {
            if (row.userId() == null || row.username() == null) continue;
            if (excluding != null && row.userId().equals(excluding.id())) continue;
            byId.put(row.userId(), row.username());
        }
        if (byId.isEmpty()) return List.of();
        var channel = channelService.requireById(parent.channelId());
        var stillMembers = channelService.membersAmong(channel, byId.keySet());
        return byId.entrySet().stream()
                .filter(e -> stillMembers.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .toList();
    }

    @ReadOnly
    public List<Message> threadReplies(Long parentId, User viewer) {
        var parent = requireById(parentId);
        var channel = channelService.requireById(parent.channelId());
        channelService.requireMember(channel, viewer);
        return messageRepository.findLiveReplies(parent.id());
    }

    @ReadOnly
    public List<Message> threadRepliesFor(Message parent) {
        return messageRepository.findLiveReplies(parent.id());
    }

    @ReadOnly
    public long threadReplyCount(Long parentId) {
        return messageRepository.countLiveReplies(parentId);
    }

    @ReadOnly
    public Map<Long, Long> threadReplyCounts(Collection<Long> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) return Map.of();
        var rows = messageRepository.countRepliesByParentIds(parentIds);
        var out = new HashMap<Long, Long>(rows.size());
        for (var row : rows) {
            out.put(row.id(), row.count());
        }
        return out;
    }

    @ReadOnly
    public Message requireById(Long id) {
        return messageRepository.findLiveById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + id));
    }

    public Message edit(Long messageId, User actor, String newBody) {
        return editWithHook(messageId, actor, newBody, null);
    }

    public Message editWithHook(Long messageId, User actor, String newBody,
                                @Nullable Consumer<Message> inTxHook) {
        validate(newBody);
        String trimmed = newBody.trim();
        return txManager.executeWrite(status -> {
            var message = requireById(messageId);
            var channel = channelService.requireById(message.channelId());
            channelService.requireWriteAccess(channel, actor);
            if (!message.authorId().equals(actor.id())) {
                throw new AccessDeniedException("Only the author can edit this message.");
            }
            messageRepository.updateBody(message.id(), trimmed, Instant.now());
            var updated = requireById(message.id());
            mentionService.syncMentions(updated.id(), channel, actor.id(), updated.bodyMarkdown(), false);
            if (inTxHook != null) {
                inTxHook.accept(updated);
            }
            var filenames = messageRepository.findIndexFilenames(updated.id());
            long msgId = updated.id();
            long tenantId = channel.tenantId();
            long chId = channel.id();
            String authorUsername = actor.username();
            String bodyMd = updated.bodyMarkdown();
            TxCallbacks.afterCommit(status, () ->
                    messageIndex.indexChannelMessage(msgId, tenantId, chId, authorUsername, bodyMd, filenames));
            return updated;
        });
    }

    /**
     * Permanently deletes a channel message (and any thread replies + attachments under it),
     * crediting attachment storage quotas back and removing Lucene docs and files after commit.
     *
     * <p>Security &amp; concurrency invariants:
     * <ul>
     *   <li>Locks the message via {@link MessageRepository#findByIdAndTenantIdForUpdate} so a
     *       caller can never acquire a {@code FOR UPDATE} row lock on another tenant's message.</li>
     *   <li>Requires current channel membership ({@link ChannelService#isMember}) before checking
     *       author/channel-admin authority, preventing a kicked/departed member from cascading a
     *       parent delete onto current members' replies. Intentionally does <em>not</em> block on
     *       {@code channel.isArchived()} so current members can still retract their own messages
     *       in archived channels.</li>
     *   <li>Follows the global DB lock hierarchy {@code channels -> messages(id ASC) ->
     *       attachments(id ASC) -> user_storage(user_id ASC)} shared with
     *       {@link ChannelService#destroy}, {@link UserFileService#delete}, and
     *       {@code RetentionPurgeScheduler} to stay deadlock-free.</li>
     * </ul>
     */
    public DeletedMessage delete(Long messageId, User actor) {
        return txManager.executeWrite(status -> {
            var message = messageRepository.findByIdAndTenantIdForUpdate(messageId, actor.tenantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
            var channel = channelService.requireById(actor.tenantId(), message.channelId());
            if (!channelService.isMember(channel, actor)) {
                throw new AccessDeniedException("You must be a member of this channel to delete messages.");
            }
            boolean isAuthor = message.authorId().equals(actor.id());
            if (!isAuthor && !channelService.isAdmin(channel, actor)) {
                throw new AccessDeniedException("Only the author or a channel admin can delete this message.");
            }

            long channelId = channel.id();
            Long parentId = message.parentId();

            // Lock replies (in ascending id order) -> attachments (in ascending id order) -> user_storage (user_id ASC).
            var replyIds = messageRepository.lockReplyIdsByParentId(messageId);
            var doomedIds = new ArrayList<Long>(replyIds.size() + 1);
            doomedIds.addAll(replyIds);
            doomedIds.add(messageId);

            attachmentRepository.lockByMessageIdsIncludingReplies(List.of(messageId));
            var liveCredits = attachmentRepository.findLiveCreditsByMessageIdsIncludingReplies(List.of(messageId));
            var fileKeys = liveCredits.stream().map(AttachmentCreditRow::storageKey).toList();
            var creditsByUser = ChannelService.sumCreditsByUser(liveCredits);

            attachmentRepository.deleteByMessageIdIn(doomedIds);
            reactionRepository.deleteByMessageIdIn(doomedIds);
            mentionRepository.deleteByMessageIdIn(doomedIds);
            messageRepository.deleteByIdIn(doomedIds);

            if (!creditsByUser.isEmpty()) {
                attachmentHook.releaseQuotaCredits(creditsByUser);
            }
            var doomedSnapshot = List.copyOf(doomedIds);
            var fileKeysSnapshot = List.copyOf(fileKeys);
            TxCallbacks.afterCommit(status, () -> messageIndex.deleteChannelMessages(doomedSnapshot));
            TxCallbacks.afterCommit(status, () -> attachmentHook.deleteChannelFiles(fileKeysSnapshot));

            return new DeletedMessage(messageId, channelId, parentId);
        });
    }

    public void reindexAfterAttachmentChange(Message message, String authorUsername,
                                             io.micronaut.transaction.@Nullable TransactionStatus<?> status) {
        var filenames = messageRepository.findIndexFilenames(message.id());
        long msgId = message.id();
        long tenantId = message.tenantId();
        long chId = message.channelId();
        String bodyMd = message.bodyMarkdown();
        TxCallbacks.afterCommit(status, () ->
                messageIndex.indexChannelMessage(msgId, tenantId, chId, authorUsername, bodyMd, filenames));
    }

    private static void validate(@Nullable String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("Message body cannot be empty");
        }
        if (body.length() > 8000) {
            throw new IllegalArgumentException("Message body too long (max 8000 chars)");
        }
    }
}
