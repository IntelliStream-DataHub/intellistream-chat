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
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.slash.PollCommand;
import ai.intellistream.chat.slash.SlashCommandService;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.PollDto;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Wires slash commands, polls, and link previews into core channel/message/conversation controllers
 * and WebSocket handlers via {@link ChannelExtrasHook}.
 */
@Singleton
public class DefaultChannelExtrasHook implements ChannelExtrasHook {

    private final SlashCommandService slashCommands;
    private final PollService pollService;
    private final LinkPreviews linkPreviews;

    public DefaultChannelExtrasHook(SlashCommandService slashCommands,
                                    PollService pollService,
                                    LinkPreviews linkPreviews) {
        this.slashCommands = slashCommands;
        this.pollService = pollService;
        this.linkPreviews = linkPreviews;
    }

    @Override
    public SlashResult dispatchSlash(Channel channel, User user, String body) {
        var result = slashCommands.dispatch(channel, user, body);
        if (!result.handled()) {
            return SlashResult.notHandled();
        }
        var notice = result.notice() == null
                ? null
                : new SlashNotice(result.notice().level(), result.notice().text());
        return new SlashResult(true, result.message(), notice);
    }

    @Override
    public @Nullable ParsedPollEdit parseEditedPollCommand(String body) {
        var parsed = PollCommand.parseEditedCommand(body);
        if (parsed == null) return null;
        return new ParsedPollEdit(parsed.question(), parsed.options(), PollCommand.bodyFor(parsed.question()));
    }

    @Override
    public void updatePoll(Message message, String question, List<String> options) {
        pollService.update(message, question, options);
    }

    @Override
    public @Nullable PollDto pollFor(long messageId, User viewer) {
        return pollService.pollFor(messageId, viewer);
    }

    @Override
    public Map<Long, PollDto> pollsForMessages(Collection<Long> messageIds, User viewer) {
        return pollService.pollsForMessages(messageIds, viewer);
    }

    @Override
    public List<MessageDto> decorateChannelMessages(long tenantId, List<MessageDto> messages) {
        return linkPreviews.decorate(tenantId, messages);
    }

    @Override
    public MessageDto decorateChannelMessage(long tenantId, MessageDto message) {
        return linkPreviews.decorate(tenantId, message);
    }

    @Override
    public List<ConversationMessageDto> decorateConversationMessages(long tenantId,
                                                                     List<ConversationMessageDto> messages) {
        return linkPreviews.decorateConversation(tenantId, messages);
    }

    @Override
    public ConversationMessageDto decorateConversationMessage(long tenantId, ConversationMessageDto message) {
        return linkPreviews.decorate(tenantId, message);
    }

    @Override
    public void unfurlChannelMessage(long tenantId, MessageDto dto) {
        linkPreviews.unfurl(tenantId, dto);
    }

    @Override
    public void unfurlConversationMessage(long tenantId, ConversationMessageDto dto) {
        linkPreviews.unfurl(tenantId, dto);
    }
}
