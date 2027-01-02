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
import ai.intellistream.chat.domain.ChannelCreationPolicy;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.AttachmentCreditRow;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Per-tenant channel lifecycle, membership, access control ({@link #requireMember} read tier vs
 * {@link #requireWriteAccess} write tier), caching, and real-time subscription revocation.
 *
 * <p>Every read and write check verifies {@code channel.tenantId().equals(user.tenantId())} BEFORE
 * applying the {@link ChannelType#PUBLIC} short-circuit, returning 404 on cross-tenant IDs to
 * prevent resource enumeration.
 */
@Singleton
public class ChannelService {

    private final ChannelRepository channelRepository;
    private final ChannelMemberRepository memberRepository;
    private final MessageRepository messageRepository;
    private final AttachmentRepository attachmentRepository;
    private final ChannelAccessCache accessCache;
    private final AppSettingsService appSettings;
    private final RateLimiter rateLimiter;
    private final WsHub wsHub;
    private final MessageIndexHook messageIndex;
    private final AttachmentHook attachmentHook;
    private final SynchronousTransactionManager<Connection> txManager;

    public ChannelService(ChannelRepository channelRepository,
                          ChannelMemberRepository memberRepository,
                          MessageRepository messageRepository,
                          AttachmentRepository attachmentRepository,
                          ChannelAccessCache accessCache,
                          AppSettingsService appSettings,
                          RateLimiter rateLimiter,
                          WsHub wsHub,
                          @Nullable MessageIndexHook messageIndex,
                          @Nullable AttachmentHook attachmentHook,
                          SynchronousTransactionManager<Connection> txManager) {
        this.channelRepository = channelRepository;
        this.memberRepository = memberRepository;
        this.messageRepository = messageRepository;
        this.attachmentRepository = attachmentRepository;
        this.accessCache = accessCache;
        this.appSettings = appSettings;
        this.rateLimiter = rateLimiter;
        this.wsHub = wsHub;
        this.messageIndex = messageIndex != null ? messageIndex : MessageIndexHook.NOOP;
        this.attachmentHook = attachmentHook != null ? attachmentHook : AttachmentHook.NOOP;
        this.txManager = txManager;
    }

    public Channel create(String name, @Nullable String description, ChannelType type,
                          User creator, boolean workspaceAdmin) {
        requireMayCreateChannel(creator, workspaceAdmin);
        String trimmedName = name == null ? "" : name.trim();
        String slug = slugify(trimmedName);
        String trimmedDescription = description == null || description.isBlank() ? null : description.trim();
        long tenantId = creator.tenantId();
        return txManager.executeWrite(status -> {
            if (channelRepository.findByTenantIdAndSlug(tenantId, slug).isPresent()) {
                throw new IllegalStateException("Channel slug already exists: " + slug);
            }
            var channel = channelRepository.save(
                    Channel.createNew(tenantId, slug, trimmedName, trimmedDescription, type, creator.id()));
            memberRepository.save(ChannelMember.createNew(tenantId, channel.id(), creator.id(), ChannelRole.ADMIN));
            return channel;
        });
    }

    private void requireMayCreateChannel(User creator, boolean workspaceAdmin) {
        if (appSettings.channelCreationPolicy(creator.tenantId()) == ChannelCreationPolicy.ADMINS_ONLY
                && !workspaceAdmin) {
            throw new AccessDeniedException(
                    "Only workspace administrators may create channels in this workspace.");
        }
        if (!rateLimiter.tryAcquire(creator, "channel-create", 10, Duration.ofHours(1))) {
            throw new RateLimitExceededException(
                    "Too many channels created recently. Try again later.");
        }
    }

    @ReadOnly
    public Channel requireById(Long id) {
        return channelRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + id));
    }

    @ReadOnly
    public Channel requireById(long tenantId, long id) {
        return channelRepository.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + id));
    }

    /** Cached channel lookup for messaging hot paths (WebSocket send / typing). Reads from primary DB on cache miss. */
    public Channel requireByIdForMessaging(Long id) {
        return accessCache.channel(id, channelId -> txManager.executeWrite(status ->
                channelRepository.findById(channelId)
                        .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + channelId))));
    }

    public Channel requireByIdForMessaging(long tenantId, long id) {
        var channel = requireByIdForMessaging(id);
        if (!Objects.equals(channel.tenantId(), tenantId)) {
            throw new ResourceNotFoundException("Channel not found: " + id);
        }
        return channel;
    }

    public void requireWriteAccessCached(Channel channel, User user) {
        requireSameTenant(channel, user);
        requireNotArchived(channel);
        if (channel.id() != null && user.id() != null
                && accessCache.hasWriteAccess(channel.id(), user.id())) {
            return;
        }
        long verBefore = accessCache.currentVersion();
        boolean member = txManager.executeWrite(status ->
                memberRepository.existsByChannelIdAndUserId(channel.id(), user.id()));
        if (!member) {
            throw new AccessDeniedException("Join the channel before posting.");
        }
        if (channel.id() != null && user.id() != null) {
            accessCache.rememberWriteAccess(channel.id(), user.id(), verBefore);
        }
    }

    public void requireMemberCached(Channel channel, User user) {
        requireSameTenant(channel, user);
        if (channel.type() == ChannelType.PUBLIC) {
            return;
        }
        long verBefore = accessCache.currentVersion();
        if (channel.id() != null && user.id() != null && accessCache.hasWriteAccess(channel.id(), user.id())) {
            return;
        }
        boolean member = txManager.executeWrite(status ->
                memberRepository.existsByChannelIdAndUserId(channel.id(), user.id()));
        if (!member) {
            throw new AccessDeniedException("Not a member of this channel.");
        }
        if (channel.id() != null && user.id() != null) {
            accessCache.rememberWriteAccess(channel.id(), user.id(), verBefore);
        }
    }

    @ReadOnly
    public Channel requireBySlug(long tenantId, String slug) {
        return channelRepository.findByTenantIdAndSlug(tenantId, slug)
                .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + slug));
    }

    @ReadOnly
    public List<Channel> listPublic(long tenantId) {
        return channelRepository.findAllLiveByTenantIdAndTypeOrderByNameAsc(tenantId, ChannelType.PUBLIC);
    }

    @ReadOnly
    public List<Channel> listForUser(User user) {
        return memberRepository.findChannelsForUser(user.id());
    }

    @ReadOnly
    public List<Long> listChannelIdsForUser(User user) {
        return memberRepository.findChannelIdsForUser(user.id());
    }

    @ReadOnly
    public Optional<ChannelMember> membership(Channel channel, User user) {
        if (!Objects.equals(channel.tenantId(), user.tenantId())) {
            return Optional.empty();
        }
        return memberRepository.findByChannelIdAndUserId(channel.id(), user.id());
    }

    @ReadOnly
    public long memberCount(Channel channel) {
        return memberRepository.countByChannelId(channel.id());
    }

    @ReadOnly
    public List<ChannelMember> members(Channel channel) {
        return memberRepository.findByChannelIdOrderByJoinedAtAsc(channel.id());
    }

    public ChannelMember join(Channel channel, User user) {
        requireSameTenant(channel, user);
        if (channel.type() != ChannelType.PUBLIC) {
            throw new AccessDeniedException("Channel is private; ask an admin to invite you.");
        }
        requireNotArchived(channel);
        return txManager.executeWrite(status -> {
            memberRepository.insertMemberIgnore(channel.tenantId(), channel.id(), user.id(), Instant.now());
            var membership = memberRepository.findByChannelIdAndUserId(channel.id(), user.id()).orElseThrow();
            if (memberRepository.findByChannelIdAndRoleForUpdate(channel.id(), ChannelRole.ADMIN).isEmpty()) {
                memberRepository.updateRole(membership.id(), ChannelRole.ADMIN);
                membership = memberRepository.findByChannelIdAndUserId(channel.id(), user.id()).orElseThrow();
            }
            Long channelId = channel.id();
            TxCallbacks.afterCommit(status, () -> accessCache.evictMemberUsernames(channelId));
            return membership;
        });
    }

    public void leave(Channel channel, User user) {
        requireSameTenant(channel, user);
        removeMembership(channel, user);
    }

    public void removeMember(Channel channel, User target, User actor) {
        requireSameTenant(channel, actor);
        requireSameTenant(channel, target);
        if (actor.id().equals(target.id())) {
            removeMembership(channel, actor);
            return;
        }
        requireAdmin(channel, actor);
        removeMembership(channel, target);
    }

    private void removeMembership(Channel channel, User user) {
        txManager.executeWrite(status -> {
            var membership = memberRepository.findByChannelIdAndUserId(channel.id(), user.id())
                    .orElseThrow(() -> new ResourceNotFoundException("Not a member of this channel."));
            if (membership.role() == ChannelRole.ADMIN) {
                boolean anotherAdminRemains = memberRepository
                        .findByChannelIdAndRoleForUpdate(channel.id(), ChannelRole.ADMIN).stream()
                        .anyMatch(m -> !m.userId().equals(user.id()));
                if (!anotherAdminRemains) {
                    var successors = memberRepository.findOthersOldestFirst(channel.id(), user.id(), 1);
                    for (var successor : successors) {
                        memberRepository.updateRole(successor.id(), ChannelRole.ADMIN);
                    }
                }
            }
            memberRepository.deleteByChannelIdAndUserId(channel.id(), user.id());
            Long channelId = channel.id();
            Long userId = user.id();
            TxCallbacks.afterCommit(status, () -> accessCache.evictMember(channelId, userId));
            TxCallbacks.afterCommit(status, () -> wsHub.revokeChannelSubscription(channelId, userId));
            return null;
        });
    }

    public Channel rename(Channel channel, String name, @Nullable String description, User actor) {
        requireAdmin(channel, actor);
        requireNotArchived(channel);
        String trimmedName = name == null ? "" : name.trim();
        String slug = slugify(trimmedName);
        String trimmedDescription = description == null || description.isBlank() ? null : description.trim();
        return txManager.executeWrite(status -> {
            if (channelRepository.existsByTenantIdAndSlugAndIdNot(channel.tenantId(), slug, channel.id())) {
                throw new IllegalStateException("Channel slug already exists: " + slug);
            }
            channelRepository.renameById(channel.id(), slug, trimmedName, trimmedDescription);
            Long channelId = channel.id();
            TxCallbacks.afterCommit(status, () -> accessCache.evictChannel(channelId));
            return channelRepository.findById(channelId)
                    .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + channelId));
        });
    }

    public ChannelMember invite(Channel channel, User invitee, User actor) {
        requireWriteAccess(channel, actor);
        requireSameTenant(channel, invitee);
        return txManager.executeWrite(status -> {
            memberRepository.insertMemberIgnore(channel.tenantId(), channel.id(), invitee.id(), Instant.now());
            Long channelId = channel.id();
            TxCallbacks.afterCommit(status, () -> accessCache.evictMemberUsernames(channelId));
            return memberRepository.findByChannelIdAndUserId(channelId, invitee.id()).orElseThrow();
        });
    }

    public boolean setFavourite(Channel channel, User user, boolean favourite) {
        requireSameTenant(channel, user);
        return txManager.executeWrite(status -> {
            var membership = memberRepository.findByChannelIdAndUserId(channel.id(), user.id())
                    .orElseThrow(() -> new AccessDeniedException(
                            "Join the channel before adding it to your favourites."));
            memberRepository.updateFavourite(membership.id(), favourite);
            return favourite;
        });
    }

    public void promote(Channel channel, User target, User actor) {
        requireAdmin(channel, actor);
        requireSameTenant(channel, target);
        txManager.executeWrite(status -> {
            var membership = memberRepository.findByChannelIdAndUserId(channel.id(), target.id())
                    .orElseThrow(() -> new IllegalArgumentException("User is not a member"));
            memberRepository.updateRole(membership.id(), ChannelRole.ADMIN);
            return null;
        });
    }

    public void demote(Channel channel, User target, User actor) {
        requireAdmin(channel, actor);
        requireSameTenant(channel, target);
        txManager.executeWrite(status -> {
            var membership = memberRepository.findByChannelIdAndUserId(channel.id(), target.id())
                    .orElseThrow(() -> new IllegalArgumentException("User is not a member"));
            if (membership.role() != ChannelRole.ADMIN) {
                return null;
            }
            long otherAdmins = memberRepository.findByChannelIdAndRoleForUpdate(channel.id(), ChannelRole.ADMIN)
                    .stream()
                    .filter(m -> !m.userId().equals(target.id()))
                    .count();
            if (otherAdmins == 0) {
                throw new IllegalStateException("Cannot demote the last admin — promote someone else first");
            }
            memberRepository.updateRole(membership.id(), ChannelRole.MEMBER);
            return null;
        });
    }

    public Channel archive(Channel channel, User actor, boolean workspaceAdmin) {
        requireChannelOrWorkspaceAdmin(channel, actor, workspaceAdmin);
        if (channel.isArchived()) {
            return channel;
        }
        return txManager.executeWrite(status -> {
            channelRepository.setArchivedById(channel.id(), Instant.now(), actor.id(), actor.username());
            Long channelId = channel.id();
            TxCallbacks.afterCommit(status, () -> accessCache.evictChannel(channelId));
            return channelRepository.findById(channelId)
                    .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + channelId));
        });
    }

    public Channel unarchive(Channel channel, User actor, boolean workspaceAdmin) {
        requireChannelOrWorkspaceAdmin(channel, actor, workspaceAdmin);
        if (!channel.isArchived()) {
            return channel;
        }
        return txManager.executeWrite(status -> {
            channelRepository.setArchivedById(channel.id(), null, null, null);
            Long channelId = channel.id();
            TxCallbacks.afterCommit(status, () -> accessCache.evictChannel(channelId));
            return channelRepository.findById(channelId)
                    .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + channelId));
        });
    }

    @ReadOnly
    public List<Channel> listArchived(long tenantId) {
        return channelRepository.findAllArchivedByTenantIdOrderByArchivedAtDesc(tenantId);
    }

    public void requireCanDestroy(boolean workspaceAdmin) {
        if (!workspaceAdmin) {
            throw new AccessDeniedException(
                    "Deleting a channel requires a workspace administrator. Archive it instead.");
        }
    }

    /**
     * Permanently destroys a channel and all its messages/attachments, crediting uploaders' storage
     * quotas and evicting caches/Lucene/files after commit.
     *
     * <p>Follows the global DB lock hierarchy {@code channels(id) -> messages(id ASC) ->
     * attachments(id ASC) -> user_storage(user_id ASC)} shared with {@link MessageService#delete},
     * {@link UserFileService#delete}, and {@code RetentionPurgeScheduler} so concurrent deletes and
     * message inserts serialize cleanly without deadlocks.
     */
    public void destroy(Channel channel, User actor, boolean workspaceAdmin) {
        requireSameTenant(channel, actor);
        requireCanDestroy(workspaceAdmin);
        txManager.executeWrite(status -> {
            long channelId = channelRepository.lockByIdAndTenantId(channel.id(), actor.tenantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + channel.id()));
            var messageIds = messageRepository.lockIdsByChannel(channelId);
            attachmentRepository.lockByChannel(channelId);
            var liveCredits = attachmentRepository.findLiveCreditsByChannel(channelId);
            var fileKeys = liveCredits.stream().map(AttachmentCreditRow::storageKey).toList();
            var creditsByUser = sumCreditsByUser(liveCredits);

            channelRepository.deleteChannelById(channelId);
            if (!creditsByUser.isEmpty()) {
                attachmentHook.releaseQuotaCredits(creditsByUser);
            }
            TxCallbacks.afterCommit(status, () -> accessCache.evictChannel(channelId));
            TxCallbacks.afterCommit(status, () -> messageIndex.deleteChannelMessages(messageIds));
            TxCallbacks.afterCommit(status, () -> attachmentHook.deleteChannelFiles(fileKeys));
            return null;
        });
    }

    public void revokeAllSubscriptions(long channelId) {
        wsHub.revokeAllForChannel(channelId);
    }

    public boolean isMember(Channel channel, User user) {
        if (!Objects.equals(channel.tenantId(), user.tenantId())) {
            return false;
        }
        return txManager.executeRead(status ->
                memberRepository.existsByChannelIdAndUserId(channel.id(), user.id()));
    }

    @ReadOnly
    public Set<Long> membersAmong(Channel channel, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) return Set.of();
        return Set.copyOf(memberRepository.findMemberUserIdsAmong(channel.id(), userIds));
    }

    public boolean isAdmin(Channel channel, User user) {
        if (!Objects.equals(channel.tenantId(), user.tenantId())) {
            return false;
        }
        return txManager.executeRead(status ->
                memberRepository.findByChannelIdAndUserId(channel.id(), user.id())
                        .map(m -> m.role() == ChannelRole.ADMIN)
                        .orElse(false));
    }

    public void requireMember(Channel channel, User user) {
        requireSameTenant(channel, user);
        if (channel.type() == ChannelType.PUBLIC) {
            return;
        }
        if (!isMember(channel, user)) {
            throw new AccessDeniedException("Not a member of this channel.");
        }
    }

    public void requireWriteAccess(Channel channel, User user) {
        requireSameTenant(channel, user);
        requireNotArchived(channel);
        if (!isMember(channel, user)) {
            throw new AccessDeniedException("Join the channel before posting.");
        }
    }

    public void requireAdmin(Channel channel, User user) {
        requireSameTenant(channel, user);
        if (!isAdmin(channel, user)) {
            throw new AccessDeniedException("Channel admin role required.");
        }
    }

    private void requireChannelOrWorkspaceAdmin(Channel channel, User user, boolean workspaceAdmin) {
        requireSameTenant(channel, user);
        if (workspaceAdmin || isAdmin(channel, user)) {
            return;
        }
        throw new AccessDeniedException("Channel admin or workspace admin role required.");
    }

    private static void requireSameTenant(Channel channel, User user) {
        if (channel == null || user == null || !Objects.equals(channel.tenantId(), user.tenantId())) {
            throw new ResourceNotFoundException("Channel not found: " + (channel == null ? null : channel.id()));
        }
    }

    private static void requireNotArchived(Channel channel) {
        if (channel.isArchived()) {
            throw new AccessDeniedException(
                    "This channel is archived and read-only. Unarchive it to post again.");
        }
    }

    public static String slugify(@Nullable String name) {
        if (name == null) {
            throw new IllegalArgumentException("Channel name is required");
        }
        String slug = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.length() > 80) {
            slug = slug.substring(0, 80).replaceAll("-+$", "");
        }
        if (slug.isEmpty()) {
            throw new IllegalArgumentException("Channel name must contain at least one letter or digit");
        }
        return slug;
    }

    static Map<Long, Long> sumCreditsByUser(List<AttachmentCreditRow> rows) {
        if (rows == null || rows.isEmpty()) return Map.of();
        var credits = new HashMap<Long, Long>();
        for (var r : rows) {
            if (r.authorId() != null && r.sizeBytes() > 0) {
                credits.merge(r.authorId(), r.sizeBytes(), Long::sum);
            }
        }
        return credits;
    }
}
