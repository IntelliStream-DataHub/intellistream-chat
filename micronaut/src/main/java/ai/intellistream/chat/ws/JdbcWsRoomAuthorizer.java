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

package ai.intellistream.chat.ws;

import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationRepository;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ChannelAccessCache;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;

import java.sql.Connection;

/**
 * Micronaut Data JDBC implementation of {@link WsRoomAuthorizer}, backed by
 * {@link ChannelAccessCache} with strict tenant ownership checks BEFORE any {@code PUBLIC} channel
 * short-circuit.
 *
 * <p><b>Primary-DB read invariant:</b> every cache-miss lookup and membership existence check runs
 * inside {@code txManager.executeWrite(...)} (routed to the primary writer pool, NEVER the read
 * replica). Reading membership from a lagging replica would let a kicked/departed user regain a
 * live WebSocket subscription during replication lag AND re-poison {@link ChannelAccessCache}'s
 * 60-second write-access cache (because {@code versionBeforeRead} is captured after eviction
 * already completed). Transactions are still opened programmatically ONLY on cache misses so
 * cached subscribes borrow zero Hikari connections during reconnect storms.
 */
@Singleton
public class JdbcWsRoomAuthorizer implements WsRoomAuthorizer {

    private final SynchronousTransactionManager<Connection> txManager;
    private final ChannelRepository channels;
    private final ChannelMemberRepository channelMembers;
    private final ConversationRepository conversations;
    private final ConversationMemberRepository conversationMembers;
    private final ChannelAccessCache accessCache;

    public JdbcWsRoomAuthorizer(SynchronousTransactionManager<Connection> txManager,
                                ChannelRepository channels,
                                ChannelMemberRepository channelMembers,
                                ConversationRepository conversations,
                                ConversationMemberRepository conversationMembers,
                                ChannelAccessCache accessCache) {
        this.txManager = txManager;
        this.channels = channels;
        this.channelMembers = channelMembers;
        this.conversations = conversations;
        this.conversationMembers = conversationMembers;
        this.accessCache = accessCache;
    }

    @Override
    public void requireChannelRead(long channelId, User user) {
        if (user.tenantId() == null) {
            throw new AccessDeniedException("Not a member of channel " + channelId);
        }
        long versionBeforeRead = accessCache.currentVersion();
        // Primary read on cache miss inside this authorizer so WS subscribe misses read fresh channel state.
        var channel = accessCache.channel(channelId, id -> txManager.executeWrite(status ->
                channels.findById(id).orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + id))));
        // CRITICAL: enforce tenant isolation BEFORE the PUBLIC channel short-circuit so a user in
        // Tenant B can never subscribe to (or even probe the existence of) Tenant A's channels.
        if (!user.tenantId().equals(channel.tenantId())) {
            throw new ResourceNotFoundException("Channel not found: " + channelId);
        }
        if (channel.type() == ChannelType.PUBLIC) {
            return;
        }
        if (user.id() == null) {
            throw new AccessDeniedException("Not a member of channel " + channelId);
        }
        if (accessCache.hasWriteAccess(channelId, user.id())) {
            return;
        }
        // MANDATORY primary read: prevents replica-lag authz bypass AND ChannelAccessCache poisoning.
        boolean isMember = txManager.executeWrite(status ->
                channelMembers.existsByChannelIdAndUserId(channelId, user.id()));
        if (!isMember) {
            throw new AccessDeniedException("Not a member of channel " + channelId);
        }
        if (!channel.isArchived()) {
            accessCache.rememberWriteAccess(channelId, user.id(), versionBeforeRead);
        }
    }

    @Override
    public void requireConversationRead(long conversationId, User user) {
        if (user.id() == null || user.tenantId() == null) {
            throw new AccessDeniedException("Not a member of conversation " + conversationId);
        }
        // MANDATORY primary read: prevents departed group-DM members from re-subscribing during replica lag.
        txManager.executeWrite(status -> {
            var conversation = conversations.findByIdAndTenantId(conversationId, user.tenantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Conversation not found: " + conversationId));
            if (!conversationMembers.existsByConversationIdAndUserId(conversation.id(), user.id())) {
                throw new AccessDeniedException("Not a member of conversation " + conversationId);
            }
            return null;
        });
    }
}
