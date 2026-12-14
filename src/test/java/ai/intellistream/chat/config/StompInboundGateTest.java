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

package ai.intellistream.chat.config;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.SuspendedSessionEvictor;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.access.AccessDeniedException;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The inbound STOMP gate is an allow-list: a frame is let through because its destination is one
 * the application uses, not because nothing objected to it. These tests hand the interceptor the
 * frames a client can actually put on the wire and pin which ones reach the broker.
 *
 * <p>The broker matches subscriptions as Ant patterns, which is why the refused cases are mostly
 * patterns: each one is a subscription to rooms or queues the subscriber was never checked against.
 */
class StompInboundGateTest {

    private ChannelService channels;
    private ConversationService conversations;
    private ChannelInterceptor gate;
    private final User carol = new User("sub-carol", "carol", "carol@example.test", "Carol");

    @BeforeEach
    void setUp() {
        channels = mock(ChannelService.class);
        conversations = mock(ConversationService.class);
        gate = new StompAuthorizationConfig(channels, conversations, mock(CurrentUser.class),
                mock(RateLimiter.class), mock(SuspensionRegistry.class),
                mock(SuspendedSessionEvictor.class)).inboundInterceptor();
    }

    private Message<byte[]> frame(StompCommand command, String destination) {
        var accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId("s1");
        var attrs = new HashMap<String, Object>();
        attrs.put(StompAuthorizationConfig.SESSION_USER_KEY, carol);
        accessor.setSessionAttributes(attrs);
        if (destination != null) accessor.setDestination(destination);
        if (command == StompCommand.SUBSCRIBE) accessor.setSubscriptionId("sub-0");
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private Message<?> pass(StompCommand command, String destination) {
        return gate.preSend(frame(command, destination), null);
    }

    // ------------------------------------------------------------------ SUBSCRIBE

    /**
     * The budget counts every SUBSCRIBE on a session, to an open destination as much as to a room,
     * and the frame past it is dropped rather than answered.
     */
    @org.junit.jupiter.api.Test
    void subscribeBudget_dropsTheFramePastTheLimitOnOneSession() {
        var limiter = mock(RateLimiter.class);
        when(limiter.isEnabled()).thenReturn(true);
        var limited = new StompAuthorizationConfig(channels, conversations, mock(CurrentUser.class),
                limiter, mock(SuspensionRegistry.class),
                mock(SuspendedSessionEvictor.class)).inboundInterceptor();
        var attrs = new java.util.concurrent.ConcurrentHashMap<String, Object>();
        attrs.put(StompAuthorizationConfig.SESSION_USER_KEY, carol);
        java.util.function.Supplier<Message<?>> subscribe = () -> {
            var accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
            accessor.setSessionId("s1");
            accessor.setSessionAttributes(attrs);
            accessor.setDestination("/topic/presence");
            accessor.setSubscriptionId("sub-0");
            return limited.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), null);
        };
        for (int i = 1; i <= 2000; i++) {
            assertThat(subscribe.get()).as("SUBSCRIBE #%d", i).isNotNull();
        }
        assertThat(subscribe.get()).as("SUBSCRIBE #2001").isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/topic/channels/*",
            "/topic/channels/**",
            "/topic/channels/2/*",
            "/topic/channels/2/**",
            "/topic/channels/?",
            "/topic/channels/{id}",
            "/topic/conversations/*",
            "/topic/conversations/**",
            "/topic/**",
            "/topic/*",
            "/**",
            "/queue/**",
            "/queue/*",
            "/queue/notices",
            "/queue/notices-users1",
            "/queue/channel-alerts-user*",
            "/user/queue/*",
            "/user/queue/**",
            "/user/bob/queue/notices",
            "/user/queue/unknown",
            "/topic/presence/*",
            "/topic/users/1",
            "/topic/other",
            "/app/channels/1/send",
            "/topic/channels/",
            "/topic/channels/2/typing/extra",
            ""
    })
    void subscribeToAnythingButAKnownDestinationIsRefused(String destination) {
        assertThatThrownBy(() -> pass(StompCommand.SUBSCRIBE, destination))
                .isInstanceOf(AccessDeniedException.class);
        // Refused on the shape of the destination alone: no membership was looked up for it.
        verifyNoInteractions(channels, conversations);
    }

    @Test
    void subscribeWithoutADestinationIsRefused() {
        assertThatThrownBy(() -> pass(StompCommand.SUBSCRIBE, null))
                .isInstanceOf(AccessDeniedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/topic/presence",
            "/topic/users",
            "/user/queue/notices",
            "/user/queue/channel-alerts",
            "/user/queue/conversation-alerts",
            "/user/queue/calls"
    })
    void theDestinationsEveryClientUsesAreAccepted(String destination) {
        assertThat(pass(StompCommand.SUBSCRIBE, destination)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/topic/channels/2", "/topic/channels/2/typing"})
    void aChannelTopicIsAcceptedForAMember(String destination) {
        var channel = mock(Channel.class);
        when(channels.requireByIdForMessaging(2L)).thenReturn(channel);

        assertThat(pass(StompCommand.SUBSCRIBE, destination)).isNotNull();
        verify(channels).requireMemberCached(channel, carol);
    }

    @Test
    void aChannelTopicIsRefusedForANonMember() {
        var channel = mock(Channel.class);
        when(channels.requireByIdForMessaging(2L)).thenReturn(channel);
        doThrow(new AccessDeniedException("not a member")).when(channels).requireMemberCached(any(), any());

        assertThatThrownBy(() -> pass(StompCommand.SUBSCRIBE, "/topic/channels/2"))
                .isInstanceOf(AccessDeniedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/topic/conversations/1", "/topic/conversations/1/typing"})
    void aConversationTopicIsAcceptedForAMember(String destination) {
        var conversation = mock(Conversation.class);
        when(conversations.requireByIdCached(1L)).thenReturn(conversation);

        assertThat(pass(StompCommand.SUBSCRIBE, destination)).isNotNull();
        verify(conversations).requireMemberCached(conversation, carol);
    }

    @Test
    void aConversationTopicIsRefusedForANonMember() {
        var conversation = mock(Conversation.class);
        when(conversations.requireByIdCached(1L)).thenReturn(conversation);
        doThrow(new AccessDeniedException("not a member"))
                .when(conversations).requireMemberCached(any(), any());

        assertThatThrownBy(() -> pass(StompCommand.SUBSCRIBE, "/topic/conversations/1"))
                .isInstanceOf(AccessDeniedException.class);
    }

    // ------------------------------------------------------------------ SEND

    @ParameterizedTest
    @ValueSource(strings = {
            "/app/channels/2/send",
            "/app/channels/2/typing",
            "/app/conversations/1/send",
            "/app/presence/activity",
            "/app/calls/invite"
    })
    void sendToTheApplicationIsAccepted(String destination) {
        assertThat(pass(StompCommand.SEND, destination)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/topic/channels/2",
            "/topic/channels/2/typing",
            "/topic/conversations/1",
            "/topic/presence",
            "/topic/users",
            "/queue/notices",
            "/queue/notices-users1",
            "/user/bob/queue/notices",
            "/user/queue/notices",
            "/app",
            "app/channels/2/send",
            ""
    })
    void sendStraightToTheBrokerOrToAnotherUserIsRefused(String destination) {
        assertThatThrownBy(() -> pass(StompCommand.SEND, destination))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void sendWithoutADestinationIsRefused() {
        assertThatThrownBy(() -> pass(StompCommand.SEND, null))
                .isInstanceOf(AccessDeniedException.class);
    }

    /**
     * MESSAGE is the server's frame, but nothing stops a client from writing one, and the broker
     * routes on the message type that both SEND and MESSAGE map to. A gate that tested the verb
     * would wave it through.
     */
    @Test
    void aClientFrameLabelledMessageIsHeldToTheSameRule() {
        assertThatThrownBy(() -> pass(StompCommand.MESSAGE, "/topic/channels/2"))
                .isInstanceOf(AccessDeniedException.class);
    }

    // ------------------------------------------------------------------ everything else

    @Test
    void framesThatCarryNoDestinationDecisionPassUntouched() {
        assertThat(pass(StompCommand.UNSUBSCRIBE, null)).isNotNull();
        assertThat(pass(StompCommand.DISCONNECT, null)).isNotNull();
    }
}
