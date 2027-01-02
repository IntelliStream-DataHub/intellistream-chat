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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.AttachmentCreditRow;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.ConversationReactionRepository;
import ai.intellistream.chat.repository.ConversationRepository;
import ai.intellistream.chat.repository.CounterpartUserRow;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Per-tenant private off-channel conversations: 1-to-1 DMs (including self-DMs) and named group DMs.
 */
@Singleton
public class ConversationService {

    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final long ACCESS_CACHE_TTL_NANOS = Duration.ofSeconds(60).toNanos();
    private static final int ACCESS_CACHE_MAX_ENTRIES = 100_000;

    private record CachedConversation(Conversation value, long expiresAtNanos) {}
    private record ConvMemberKey(long conversationId, long userId) {}

    private final ConcurrentHashMap<Long, CachedConversation> convCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ConvMemberKey, Long> memberCache = new ConcurrentHashMap<>();
    private final AtomicLong memberCacheVersion = new AtomicLong();
    /**
     * Guards {@code memberCacheVersion} checks/increments paired with {@code memberCache} writes/evictions
     * (matching {@link ChannelAccessCache}) so a racing {@link #requireMemberCached} read captured before
     * {@link #leave} can never repopulate a departed member for the TTL window.
     */
    private final Object cacheWriteLock = new Object();

    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final ConversationMessageRepository messages;
    private final ConversationAttachmentRepository attachments;
    private final ConversationReactionRepository reactions;
    private final WsHub wsHub;
    private final MessageIndexHook messageIndex;
    private final AttachmentHook attachmentHook;
    private final SynchronousTransactionManager<Connection> txManager;

    public ConversationService(ConversationRepository conversations,
                               ConversationMemberRepository members,
                               ConversationMessageRepository messages,
                               ConversationAttachmentRepository attachments,
                               ConversationReactionRepository reactions,
                               WsHub wsHub,
                               @Nullable MessageIndexHook messageIndex,
                               @Nullable AttachmentHook attachmentHook,
                               SynchronousTransactionManager<Connection> txManager) {
        this.conversations = conversations;
        this.members = members;
        this.messages = messages;
        this.attachments = attachments;
        this.reactions = reactions;
        this.wsHub = wsHub;
        this.messageIndex = messageIndex != null ? messageIndex : MessageIndexHook.NOOP;
        this.attachmentHook = attachmentHook != null ? attachmentHook : AttachmentHook.NOOP;
        this.txManager = txManager;
    }

    public Conversation directBetween(User a, User b) {
        if (!Objects.equals(a.tenantId(), b.tenantId())) {
            throw new ResourceNotFoundException("User not found");
        }
        long tenantId = a.tenantId();
        String key = directKey(a, b);
        return txManager.executeWrite(status -> {
            Instant now = Instant.now();
            conversations.insertDirectIgnore(tenantId, key, a.id(), now);
            var conv = conversations.findByTenantIdAndDmKey(tenantId, key).orElseThrow();
            members.insertMemberIgnore(tenantId, conv.id(), a.id(), now);
            members.insertMemberIgnore(tenantId, conv.id(), b.id(), now);
            return conv;
        });
    }

    public Conversation createGroup(String title, User creator, List<User> otherMembers) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("Group title is required");
        }
        if (otherMembers == null || otherMembers.isEmpty()) {
            throw new IllegalArgumentException("Group must include at least one other user");
        }
        long tenantId = creator.tenantId();
        for (User u : otherMembers) {
            if (!Objects.equals(u.tenantId(), tenantId)) {
                throw new ResourceNotFoundException("User not found");
            }
        }
        return txManager.executeWrite(status -> {
            var conv = conversations.save(
                    Conversation.createNew(tenantId, ConversationType.GROUP, title.trim(), null, creator.id()));
            Set<Long> seen = new LinkedHashSet<>();
            seen.add(creator.id());
            members.save(ConversationMember.createNew(tenantId, conv.id(), creator.id()));
            for (User u : otherMembers) {
                if (u.id() != null && seen.add(u.id())) {
                    members.save(ConversationMember.createNew(tenantId, conv.id(), u.id()));
                }
            }
            return conv;
        });
    }

    public ConversationMember addToGroup(Conversation conversation, User invitee, User actor) {
        requireMember(conversation, actor);
        requireSameTenant(conversation, invitee);
        if (conversation.type() != ConversationType.GROUP) {
            throw new IllegalArgumentException("Cannot add members to a direct conversation");
        }
        long tenantId = conversation.tenantId();
        return txManager.executeWrite(status -> {
            members.insertMemberIgnore(tenantId, conversation.id(), invitee.id(), Instant.now());
            return members.findByConversationIdAndUserId(conversation.id(), invitee.id()).orElseThrow();
        });
    }

    public void leave(Conversation conversation, User user) {
        requireSameTenant(conversation, user);
        txManager.executeWrite(status -> {
            // Check membership BEFORE conversation type so a non-member gets 404 either way.
            members.findByConversationIdAndUserId(conversation.id(), user.id())
                    .orElseThrow(() -> new ResourceNotFoundException("Not a participant in this conversation."));
            if (conversation.type() != ConversationType.GROUP) {
                throw new PublicBadRequestException("A direct message can't be left — close it instead.");
            }
            members.deleteByConversationIdAndUserId(conversation.id(), user.id());
            long conversationId = conversation.id();
            long userId = user.id();
            evictMemberCache(conversationId, userId);
            TxCallbacks.afterCommit(status, () -> {
                evictMemberCache(conversationId, userId);
                wsHub.revokeConversationSubscription(conversationId, userId);
            });
            return null;
        });
    }

    private void evictMemberCache(long conversationId, long userId) {
        synchronized (cacheWriteLock) {
            memberCacheVersion.incrementAndGet();
            memberCache.remove(new ConvMemberKey(conversationId, userId));
        }
    }

    public ConversationMessage post(Conversation conversation, User author, String body) {
        requireMemberCached(conversation, author);
        validateBody(body);
        String trimmed = body.trim();
        long tenantId = conversation.tenantId();
        return txManager.executeWrite(status -> {
            var saved = messages.save(
                    ConversationMessage.createNew(tenantId, conversation.id(), author.id(), trimmed, null));
            long msgId = saved.id();
            long convId = conversation.id();
            String username = author.username();
            String bodyMd = saved.bodyMarkdown();
            TxCallbacks.afterCommit(status, () ->
                    messageIndex.indexNewConversationMessage(msgId, tenantId, convId, username, bodyMd, List.of()));
            return saved;
        });
    }

    @ReadOnly
    public ConversationMessage requireMessageById(Long id) {
        return messages.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + id));
    }

    /**
     * Posts a thread reply under a top-level conversation message.
     *
     * <p>Security invariant: resolves {@code parentId} strictly within {@code author.tenantId()} and
     * checks conversation membership <em>before</em> validating {@code parent.isThreadReply()} so
     * non-members cannot probe DM thread-reply IDs via a 400 vs 403/404 oracle.
     */
    public ConversationMessage replyInThread(Long parentId, User author, String body) {
        validateBody(body);
        String trimmed = body.trim();
        return txManager.executeWrite(status -> {
            var parent = messages.findByIdAndTenantId(parentId, author.tenantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + parentId));
            var conversation = requireById(author.tenantId(), parent.conversationId());
            requireMember(conversation, author);
            if (parent.isThreadReply()) {
                throw new IllegalArgumentException("Cannot reply to a thread reply — reply to its parent instead");
            }
            long tenantId = conversation.tenantId();
            var saved = messages.save(
                    ConversationMessage.createNew(tenantId, conversation.id(), author.id(), trimmed, parent.id()));
            long msgId = saved.id();
            long convId = conversation.id();
            String username = author.username();
            String bodyMd = saved.bodyMarkdown();
            TxCallbacks.afterCommit(status, () ->
                    messageIndex.indexNewConversationMessage(msgId, tenantId, convId, username, bodyMd, List.of()));
            return saved;
        });
    }

    @ReadOnly
    public List<ConversationMessage> threadReplies(Long parentId, User viewer) {
        var parent = requireMessageById(parentId);
        if (!Objects.equals(parent.tenantId(), viewer.tenantId())) {
            throw new ResourceNotFoundException("Message not found: " + parentId);
        }
        var conversation = requireById(parent.conversationId());
        requireMember(conversation, viewer);
        return messages.findReplies(parent.id());
    }

    @ReadOnly
    public long threadReplyCount(Long parentId) {
        return messages.countByParentId(parentId);
    }

    @ReadOnly
    public Map<Long, Long> threadReplyCounts(Collection<Long> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) return Map.of();
        var rows = messages.countRepliesByParentIds(parentIds);
        var out = new HashMap<Long, Long>(rows.size());
        for (var row : rows) {
            out.put(row.id(), row.count());
        }
        return out;
    }

    @ReadOnly
    public List<String> threadParticipants(Long parentId, @Nullable User excluding) {
        var parent = requireMessageById(parentId);
        var rows = messages.findThreadParticipants(parentId);
        if (rows.isEmpty()) return List.of();
        var byId = new LinkedHashMap<Long, String>(rows.size());
        for (var row : rows) {
            if (row.userId() == null || row.username() == null) continue;
            if (excluding != null && row.userId().equals(excluding.id())) continue;
            byId.put(row.userId(), row.username());
        }
        if (byId.isEmpty()) return List.of();
        var stillMembers = members.findByConversationIdOrderByJoinedAtAsc(parent.conversationId())
                .stream().map(ConversationMember::userId).collect(Collectors.toSet());
        return byId.entrySet().stream()
                .filter(e -> stillMembers.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .toList();
    }

    public ConversationMessage editMessage(Long messageId, User actor, String newBody) {
        validateBody(newBody);
        String trimmed = newBody.trim();
        return txManager.executeWrite(status -> {
            var message = requireMessageById(messageId);
            if (!Objects.equals(message.tenantId(), actor.tenantId())) {
                throw new ResourceNotFoundException("Message not found: " + messageId);
            }
            var conversation = requireById(message.conversationId());
            requireMember(conversation, actor);
            if (!message.authorId().equals(actor.id())) {
                throw new AccessDeniedException("You can only edit your own messages.");
            }
            messages.updateBody(message.id(), trimmed, Instant.now());
            var updated = requireMessageById(message.id());
            var filenames = messages.findIndexFilenames(updated.id());
            long msgId = updated.id();
            long tenantId = conversation.tenantId();
            long convId = conversation.id();
            String username = actor.username();
            String bodyMd = updated.bodyMarkdown();
            TxCallbacks.afterCommit(status, () ->
                    messageIndex.indexConversationMessage(msgId, tenantId, convId, username, bodyMd, filenames));
            return updated;
        });
    }

    public ConversationMessage deleteMessage(Long messageId, User actor, boolean workspaceAdmin) {
        return txManager.executeWrite(status -> {
            // Tenant-scoped FOR UPDATE so cross-tenant attempts never lock another tenant's row.
            var message = messages.findByIdAndTenantIdForUpdate(messageId, actor.tenantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + messageId));
            var conversation = requireById(actor.tenantId(), message.conversationId());
            requireMember(conversation, actor);
            boolean isAuthor = message.authorId().equals(actor.id());
            if (!isAuthor && !workspaceAdmin) {
                throw new AccessDeniedException("You can only delete your own messages.");
            }
            var doomed = new ArrayList<Long>();
            doomed.add(message.id());
            if (!message.isThreadReply()) {
                doomed.addAll(messages.lockReplyIdsByParentId(message.id()));
            }
            attachments.lockByMessageIds(doomed);
            var liveCredits = attachments.findLiveCreditsByMessageIds(doomed);
            var fileKeys = liveCredits.stream().map(AttachmentCreditRow::storageKey).toList();
            var creditsByUser = ChannelService.sumCreditsByUser(liveCredits);

            attachments.deleteByConversationMessageIdIn(doomed);
            reactions.deleteByConversationMessageIdIn(doomed);
            messages.deleteByIdIn(doomed);
            if (!creditsByUser.isEmpty()) {
                attachmentHook.releaseQuotaCredits(creditsByUser);
            }
            var doomedSnapshot = List.copyOf(doomed);
            var fileKeysSnapshot = List.copyOf(fileKeys);
            TxCallbacks.afterCommit(status, () -> messageIndex.deleteConversationMessages(doomedSnapshot));
            if (!fileKeysSnapshot.isEmpty()) {
                TxCallbacks.afterCommit(status, () -> attachmentHook.deleteConversationFiles(fileKeysSnapshot));
            }
            return message;
        });
    }

    public void reindexAfterAttachmentChange(ConversationMessage message, String authorUsername,
                                             io.micronaut.transaction.@Nullable TransactionStatus<?> status) {
        var filenames = messages.findIndexFilenames(message.id());
        long msgId = message.id();
        long tenantId = message.tenantId();
        long convId = message.conversationId();
        String bodyMd = message.bodyMarkdown();
        TxCallbacks.afterCommit(status, () ->
                messageIndex.indexConversationMessage(msgId, tenantId, convId, authorUsername, bodyMd, filenames));
    }

    @ReadOnly
    public List<ConversationMessage> recent(Conversation conversation, User viewer, int limit) {
        requireMember(conversation, viewer);
        int capped = Math.min(Math.max(limit, 1), DEFAULT_PAGE_SIZE);
        var rows = new ArrayList<>(messages.findRecentTopLevel(conversation.id(), capped));
        rows.sort(Comparator.comparing(ConversationMessage::createdAt).thenComparing(ConversationMessage::id));
        return rows;
    }

    @ReadOnly
    public List<ConversationMessage> after(Conversation conversation, User viewer, Instant after, int limit) {
        requireMember(conversation, viewer);
        int capped = Math.min(Math.max(limit, 1), DEFAULT_PAGE_SIZE);
        return messages.findTopLevelAfterTimestamp(conversation.id(), after, capped);
    }

    @ReadOnly
    public List<ConversationMember> members(Conversation conversation) {
        return members.findByConversationIdOrderByJoinedAtAsc(conversation.id());
    }

    @ReadOnly
    public List<Conversation> listForUser(User user) {
        return members.findConversationsForUser(user.id());
    }

    @ReadOnly
    public List<Long> listConversationIdsForUser(User user) {
        return members.findConversationIdsForUser(user.id());
    }

    @ReadOnly
    public Map<Long, CounterpartUserRow> counterpartsFor(Collection<Long> directConversationIds, User viewer) {
        if (directConversationIds == null || directConversationIds.isEmpty()) return Map.of();
        var out = new HashMap<Long, CounterpartUserRow>(directConversationIds.size());
        for (var row : members.findCounterparts(directConversationIds, viewer.id())) {
            out.putIfAbsent(row.conversationId(), row);
        }
        return out;
    }

    @ReadOnly
    public Conversation requireById(Long id) {
        return conversations.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation not found: " + id));
    }

    @ReadOnly
    public Conversation requireById(long tenantId, long id) {
        return conversations.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation not found: " + id));
    }

    /**
     * Cached conversation lookup for messaging hot paths (WebSocket send / typing). Reads from
     * the primary DB via {@code executeWrite} on cache miss (matching
     * {@link ChannelService#requireByIdForMessaging} and {@code JdbcWsRoomAuthorizer}) so
     * read-replica lag cannot serve stale or missing conversation lookups immediately after creation.
     */
    public Conversation requireByIdCached(Long id) {
        long now = System.nanoTime();
        var hit = convCache.get(id);
        if (hit != null && hit.expiresAtNanos() - now > 0) {
            return hit.value();
        }
        var loaded = txManager.executeWrite(status -> conversations.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation not found: " + id)));
        long t = System.nanoTime();
        if (convCache.size() >= ACCESS_CACHE_MAX_ENTRIES) {
            evictConvCache(t);
        }
        convCache.put(id, new CachedConversation(loaded, t + ACCESS_CACHE_TTL_NANOS));
        return loaded;
    }

    public boolean isMember(Conversation conversation, User user) {
        if (conversation == null || user == null || !Objects.equals(conversation.tenantId(), user.tenantId())) {
            return false;
        }
        return txManager.executeRead(status ->
                members.existsByConversationIdAndUserId(conversation.id(), user.id()));
    }

    public void requireMember(Conversation conversation, User user) {
        requireSameTenant(conversation, user);
        if (!isMember(conversation, user)) {
            throw new AccessDeniedException("Not a participant in this conversation.");
        }
    }

    public void requireMemberCached(Conversation conversation, User user) {
        requireSameTenant(conversation, user);
        if (conversation.id() == null || user.id() == null) {
            requireMember(conversation, user);
            return;
        }
        var key = new ConvMemberKey(conversation.id(), user.id());
        long now = System.nanoTime();
        var until = memberCache.get(key);
        if (until != null && until - now > 0) {
            return;
        }
        long ver = memberCacheVersion.get();
        // Always check primary DB on cache miss so read-replica lag cannot re-cache a departed member.
        boolean allowed = txManager.executeWrite(status ->
                members.existsByConversationIdAndUserId(conversation.id(), user.id()));
        if (!allowed) {
            throw new AccessDeniedException("Not a participant in this conversation.");
        }
        synchronized (cacheWriteLock) {
            if (memberCacheVersion.get() == ver) {
                long t = System.nanoTime();
                if (memberCache.size() >= ACCESS_CACHE_MAX_ENTRIES) {
                    memberCache.entrySet().removeIf(e -> e.getValue() - t <= 0);
                    if (memberCache.size() >= ACCESS_CACHE_MAX_ENTRIES) {
                        int drop = ACCESS_CACHE_MAX_ENTRIES / 4;
                        var it = memberCache.keySet().iterator();
                        while (it.hasNext() && drop-- > 0) {
                            it.next();
                            it.remove();
                        }
                    }
                }
                memberCache.put(key, t + ACCESS_CACHE_TTL_NANOS);
            }
        }
    }

    public void markRead(Conversation conversation, User viewer) {
        requireSameTenant(conversation, viewer);
        txManager.executeWrite(status -> {
            members.updateLastReadAt(conversation.id(), viewer.id(), Instant.now());
            return null;
        });
    }

    public @Nullable Instant markReadReturningPrevious(Conversation conversation, User viewer) {
        requireSameTenant(conversation, viewer);
        return txManager.executeWrite(status -> {
            var row = members.findByConversationIdAndUserId(conversation.id(), viewer.id()).orElse(null);
            if (row == null) return null;
            Instant previous = row.lastReadAt();
            members.updateLastReadAt(conversation.id(), viewer.id(), Instant.now());
            return previous;
        });
    }

    @ReadOnly
    public Map<Long, NotificationLevel> notifyLevelsFor(User viewer) {
        var rows = members.findNotifyLevelsForUser(viewer.id());
        var out = new HashMap<Long, NotificationLevel>(rows.size());
        for (var row : rows) {
            out.put(row.id(), row.notifyLevel());
        }
        return out;
    }

    @ReadOnly
    public @Nullable Instant lastReadAt(Conversation conversation, User viewer) {
        if (!Objects.equals(conversation.tenantId(), viewer.tenantId())) {
            return null;
        }
        return members.findByConversationIdAndUserId(conversation.id(), viewer.id())
                .map(ConversationMember::lastReadAt)
                .orElse(null);
    }

    @ReadOnly
    public Map<Long, Long> unreadCounts(User viewer, Collection<Long> convIds) {
        if (convIds == null || convIds.isEmpty()) return Map.of();
        var rows = members.countUnreadPerConversation(viewer.id(), convIds);
        var out = new HashMap<Long, Long>(rows.size());
        for (var row : rows) {
            out.put(row.id(), row.count());
        }
        return out;
    }

    private static void requireSameTenant(Conversation conversation, User user) {
        if (conversation == null || user == null || !Objects.equals(conversation.tenantId(), user.tenantId())) {
            throw new ResourceNotFoundException(
                    "Conversation not found: " + (conversation == null ? null : conversation.id()));
        }
    }

    private void evictConvCache(long now) {
        convCache.entrySet().removeIf(e -> e.getValue().expiresAtNanos() - now <= 0);
        if (convCache.size() >= ACCESS_CACHE_MAX_ENTRIES) {
            int drop = ACCESS_CACHE_MAX_ENTRIES / 4;
            var it = convCache.keySet().iterator();
            while (it.hasNext() && drop-- > 0) {
                it.next();
                it.remove();
            }
        }
    }

    private static void validateBody(@Nullable String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("Message body cannot be empty");
        }
        if (body.length() > 8000) {
            throw new IllegalArgumentException("Message body too long (max 8000 chars)");
        }
    }

    private static String directKey(User a, User b) {
        return Stream.of(a.id(), b.id())
                .sorted()
                .map(String::valueOf)
                .collect(Collectors.joining(":"));
    }
}
