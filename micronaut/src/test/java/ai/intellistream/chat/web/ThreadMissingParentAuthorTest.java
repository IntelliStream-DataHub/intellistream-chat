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

package ai.intellistream.chat.web;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.AttachmentHook;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationReactionService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.ConversationAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.security.authentication.Authentication;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ThreadMissingParentAuthorTest {

    private static User user(long id, String username) {
        return new User(id, "sub-" + id, username, username + "@example.test", true, username,
                Instant.now(), "default", false, null, null, null, HourCycle.AUTO, DateStyle.AUTO, false,
                NotificationLevel.MENTIONS, NotificationLevel.ALL, true, null, null,
                null, null, null, null, false, null, null, null);
    }

    @Test
    void channelThreadReturns404InsteadOfPromotingReplyWhenParentAuthorIsMissing() {
        var viewer = user(1L, "viewer");
        var replier = user(2L, "replier");
        var channel = new Channel(10L, "eng", "Eng", null, ChannelType.PUBLIC, 1L,
                Instant.now(), null, null, null);
        var parent = Message.preAssigned(100L, 10L, 999L, "orphan parent", Instant.now());
        var reply = new Message(101L, 10L, 2L, "live reply", Instant.now(),
                null, null, null, 100L, null, null);

        var messageService = mock(MessageService.class);
        var channelService = mock(ChannelService.class);
        var reactionService = mock(ReactionService.class);
        var userService = mock(UserService.class);
        var markdown = mock(MarkdownRenderer.class);
        var currentUser = mock(CurrentUser.class);
        var auth = mock(Authentication.class);

        when(currentUser.resolve(auth)).thenReturn(viewer);
        when(messageService.requireById(100L)).thenReturn(parent);
        when(channelService.requireById(10L)).thenReturn(channel);
        when(messageService.threadRepliesFor(parent)).thenReturn(List.of(reply));
        // Only reply author is present; parent author (999L) is missing
        when(userService.findByIdMap(anyCollection())).thenReturn(Map.of(2L, replier));

        var controller = new MessageRestController(
                messageService, channelService, reactionService, userService, markdown,
                currentUser, mock(WsHub.class), new RateLimiter(true),
                mock(ChannelAlertPublisher.class), AttachmentHook.NOOP, ChannelExtrasHook.NOOP);

        assertThatThrownBy(() -> controller.thread(100L, auth))
                .isInstanceOf(ResourceNotFoundException.class);

        // Also when no authors at all are present (previously threw NoSuchElementException -> 500)
        when(userService.findByIdMap(anyCollection())).thenReturn(Map.of());
        assertThatThrownBy(() -> controller.thread(100L, auth))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void conversationThreadReturns404InsteadOfPromotingReplyWhenParentAuthorIsMissing() {
        var viewer = user(1L, "viewer");
        var replier = user(2L, "replier");
        var conv = new Conversation(20L, ConversationType.GROUP, "Squad", null, 1L, Instant.now());
        var parent = new ConversationMessage(200L, 20L, 999L, null, "orphan parent", Instant.now(), null);
        var reply = new ConversationMessage(201L, 20L, 2L, 200L, "live reply", Instant.now(), null);

        var convService = mock(ConversationService.class);
        var userService = mock(UserService.class);
        var currentUser = mock(CurrentUser.class);
        var markdown = mock(MarkdownRenderer.class);
        var reactions = mock(ConversationReactionService.class);
        var auth = mock(Authentication.class);

        when(currentUser.resolve(auth)).thenReturn(viewer);
        when(convService.requireMessageById(200L)).thenReturn(parent);
        when(convService.requireById(20L)).thenReturn(conv);
        when(convService.threadReplies(200L, viewer)).thenReturn(List.of(reply));
        when(reactions.groupingsFor(anyCollection(), eq(viewer))).thenReturn(Map.of());
        when(markdown.resolveMentionUsernames(anyCollection())).thenReturn(Set.of());
        when(markdown.renderInConversation(any(), any())).thenReturn("<p>rendered</p>");

        var controller = new ConversationRestController(
                convService, userService, currentUser, markdown,
                mock(ai.intellistream.chat.service.ConversationAttachmentService.class),
                reactions, mock(WsHub.class), new RateLimiter(true),
                mock(ConversationAlertPublisher.class), AttachmentHook.NOOP, ChannelExtrasHook.NOOP);

        // Only reply author is present; parent author (999L) is missing
        when(userService.findByIdMap(anyCollection())).thenReturn(Map.of(2L, replier));
        assertThatThrownBy(() -> controller.thread(200L, auth))
                .isInstanceOf(ResourceNotFoundException.class);

        // Also when no authors at all are present
        when(userService.findByIdMap(anyCollection())).thenReturn(Map.of());
        assertThatThrownBy(() -> controller.thread(200L, auth))
                .isInstanceOf(ResourceNotFoundException.class);
    }
}
