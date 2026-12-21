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

import ai.intellistream.chat.domain.User;

/**
 * Membership gate invoked by {@link WsInboundGate} before adding a WebSocket client to any
 * channel or conversation topic.
 */
public interface WsRoomAuthorizer {

    /**
     * Authorizes read access to a channel topic. Public channels allow any authenticated user;
     * private channels require explicit membership. Throws {@code ResourceNotFoundException} or
     * {@code AccessDeniedException} when denied.
     */
    void requireChannelRead(long channelId, User user);

    /**
     * Authorizes read access to a conversation (DM/group DM) topic. Always requires membership.
     */
    void requireConversationRead(long conversationId, User user);
}
