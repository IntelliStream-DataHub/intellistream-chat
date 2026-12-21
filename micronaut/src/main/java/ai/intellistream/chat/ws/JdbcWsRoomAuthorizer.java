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
 * {@link ChannelAccessCache}. Transactions are opened programmatically ONLY on cache misses so
 * cached public/member subscribes borrow zero Hikari connections during reconnect storms.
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
        var channel = accessCache.channel(channelId, id -> txManager.executeRead(status ->
                channels.findById(id).orElseThrow(() -> new ResourceNotFoundException("Channel not found: " + id))));
        if (channel.type() == ChannelType.PUBLIC) {
            return;
        }
        if (user.id() == null) {
            throw new AccessDeniedException("Not a member of channel " + channelId);
        }
        if (accessCache.hasWriteAccess(channelId, user.id())) {
            return;
        }
        long versionBeforeRead = accessCache.currentVersion();
        boolean isMember = txManager.executeRead(status ->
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
        if (user.id() == null) {
            throw new AccessDeniedException("Not a member of conversation " + conversationId);
        }
        txManager.executeRead(status -> {
            if (!conversations.existsById(conversationId)) {
                throw new ResourceNotFoundException("Conversation not found: " + conversationId);
            }
            if (!conversationMembers.existsByConversationIdAndUserId(conversationId, user.id())) {
                throw new AccessDeniedException("Not a member of conversation " + conversationId);
            }
            return null;
        });
    }
}
