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
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Forwarding: quotes a readable channel message into another channel or conversation, enforcing
 * source read access, destination write access, and explicit disclosure acknowledgement when
 * forwarding out of a private channel.
 */
@Singleton
public class MessageForwardService {

    private static final int MAX_QUOTED_CHARS = 3000;
    private static final int MAX_COMMENT_CHARS = 2000;

    private final MessageRepository messages;
    private final MessageService messageService;
    private final ConversationService conversationService;
    private final ChannelService channelService;
    private final UserService userService;
    private final ZoneId defaultZone;

    public MessageForwardService(MessageRepository messages,
                                 MessageService messageService,
                                 ConversationService conversationService,
                                 ChannelService channelService,
                                 UserService userService,
                                 @Value("${ichat.default-zone:}") String defaultZone) {
        this.messages = messages;
        this.messageService = messageService;
        this.conversationService = conversationService;
        this.channelService = channelService;
        this.userService = userService;
        this.defaultZone = User.zoneOrSystemDefault(defaultZone);
    }

    @Transactional
    public MessageService.Posted forwardToChannel(Long sourceMessageId, Channel target,
                                                  @Nullable String comment,
                                                  boolean acknowledgeDisclosure, User actor) {
        var source = requireReadableSource(sourceMessageId, actor);
        var sourceChannel = channelService.requireById(source.channelId());
        if (sourceChannel.id().equals(target.id())) {
            throw new PublicBadRequestException(
                    "That message is already in this channel — quote it instead of forwarding it.");
        }
        requireDisclosureAcknowledged(sourceChannel, acknowledgeDisclosure);
        channelService.requireWriteAccess(target, actor);
        var author = userService.requireById(source.authorId());
        return messageService.postWithMentions(target, actor,
                buildBody(source, sourceChannel, author.username(), comment, actor.effectiveZone(defaultZone)));
    }

    @Transactional
    public ConversationMessage forwardToConversation(Long sourceMessageId, Conversation target,
                                                     @Nullable String comment,
                                                     boolean acknowledgeDisclosure, User actor) {
        var source = requireReadableSource(sourceMessageId, actor);
        var sourceChannel = channelService.requireById(source.channelId());
        requireDisclosureAcknowledged(sourceChannel, acknowledgeDisclosure);
        conversationService.requireMember(target, actor);
        var author = userService.requireById(source.authorId());
        return conversationService.post(target, actor,
                buildBody(source, sourceChannel, author.username(), comment, actor.effectiveZone(defaultZone)));
    }

    public static boolean requiresDisclosureAcknowledgement(Channel source) {
        return source.type() != ChannelType.PUBLIC;
    }

    private Message requireReadableSource(Long sourceMessageId, User actor) {
        var source = messages.findLiveByIdAndTenantId(sourceMessageId, actor.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("Message not found: " + sourceMessageId));
        var channel = channelService.requireById(actor.tenantId(), source.channelId());
        channelService.requireMember(channel, actor);
        return source;
    }

    private static void requireDisclosureAcknowledged(Channel source, boolean acknowledged) {
        if (requiresDisclosureAcknowledgement(source) && !acknowledged) {
            throw new PublicBadRequestException(
                    "This message is from the private channel #" + source.name()
                            + ". Forwarding it shows it to people who are not in that channel — confirm "
                            + "that you mean to.");
        }
    }

    static String buildBody(Message source, Channel channel, String authorUsername,
                            @Nullable String comment, ZoneId zone) {
        String trimmedComment = comment == null ? "" : comment.trim();
        if (trimmedComment.length() > MAX_COMMENT_CHARS) {
            throw new IllegalArgumentException("Comment too long (max " + MAX_COMMENT_CHARS + " chars)");
        }
        String permalink = "/channels/" + channel.id() + "?m=" + source.id() + "#m=" + source.id();
        var sb = new StringBuilder();
        if (!trimmedComment.isEmpty()) {
            sb.append(trimmedComment).append("\n\n");
        }
        var dateFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(zone);
        sb.append("> **@").append(authorUsername).append("** in [#")
                .append(channel.name()).append("](").append(permalink).append(") · ")
                .append(dateFormatter.format(source.createdAt()))
                .append("\n>\n");
        String body = source.bodyMarkdown() == null ? "" : source.bodyMarkdown();
        boolean truncated = body.length() > MAX_QUOTED_CHARS;
        if (truncated) {
            body = body.substring(0, MAX_QUOTED_CHARS);
        }
        for (String line : body.split("\n", -1)) {
            sb.append("> ").append(line).append('\n');
        }
        if (truncated) {
            sb.append("> …\n");
        }
        return sb.toString().stripTrailing();
    }
}
