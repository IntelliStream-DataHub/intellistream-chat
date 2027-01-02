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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.service.NotificationPreferenceService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.ConversationDto;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Delivers lightweight conversation alerts to each online participant's
 * {@code /user/queue/conversation-alerts} queue strictly by tenant-scoped {@code userId}, honoring
 * per-member effective notification levels ({@code ALL} / {@code MENTIONS} / {@code NONE}).
 */
@Singleton
public class ConversationAlertPublisher {

    private static final Logger log = LoggerFactory.getLogger(ConversationAlertPublisher.class);
    private static final String USER_QUEUE = "/user/queue/conversation-alerts";
    private static final int PREVIEW_CHARS = 200;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final ConversationService conversations;
    private final NotificationPreferenceService preferences;
    private final MentionService mentions;
    private final UserService userService;
    private final WsHub wsHub;

    public ConversationAlertPublisher(ConversationService conversations,
                                      NotificationPreferenceService preferences,
                                      MentionService mentions,
                                      UserService userService,
                                      WsHub wsHub) {
        this.conversations = conversations;
        this.preferences = preferences;
        this.mentions = mentions;
        this.userService = userService;
        this.wsHub = wsHub;
    }

    public void alert(Conversation conversation, ConversationMessage message, User author) {
        alert(conversation, message, author, List.of());
    }

    public void alert(Conversation conversation, ConversationMessage message, User author,
                      List<String> threadParticipants) {
        try {
            if (!Objects.equals(conversation.tenantId(), author.tenantId())) {
                log.warn("Refusing cross-tenant conversation alert for conversation {} and author {}",
                        conversation.id(), author.id());
                return;
            }
            String preview = preview(message.bodyMarkdown());
            String authorName = author.displayName() != null && !author.displayName().isBlank()
                    ? author.displayName()
                    : author.username();
            var memberList = conversations.members(conversation);
            if (memberList.isEmpty()) return;

            var userIds = memberList.stream().map(m -> m.userId()).toList();
            var usersById = userService.findByIdMap(userIds);
            var levels = preferences.effectiveLevelsFor(memberList, usersById);
            var handles = lowercased(mentions.extractHandles(message.bodyMarkdown()));
            boolean broadcastHandle = handles.stream().anyMatch(h -> MentionService.broadcastFor(h) != null);
            var inThread = lowercased(threadParticipants);

            for (var member : memberList) {
                if (member.userId().equals(author.id())) continue;
                User recipient = usersById.get(member.userId());
                if (recipient == null || !Objects.equals(recipient.tenantId(), conversation.tenantId())) continue;

                boolean named = broadcastHandle
                        || handles.contains(recipient.username().toLowerCase(Locale.ROOT))
                        || inThread.contains(recipient.username().toLowerCase(Locale.ROOT));
                var level = levels.getOrDefault(recipient.id(), NotificationLevel.ALL);
                if (level == NotificationLevel.NONE) continue;
                if (level == NotificationLevel.MENTIONS && !named) continue;

                String title = conversation.type() == ConversationType.DIRECT
                        ? authorName
                        : conversation.title();

                wsHub.sendToUser(recipient.id(), USER_QUEUE,
                        Map.of(
                                "conversationId", conversation.id(),
                                "type", conversation.type().name(),
                                "title", title == null ? "" : title,
                                "author", authorName,
                                "authorUsername", author.username(),
                                "messageId", message.id(),
                                "mention", named,
                                "preview", preview));
            }
        } catch (RuntimeException e) {
            log.warn("Could not publish conversation alerts for conversation {}", conversation.id(), e);
        }
    }

    public void alertSelf(Conversation conversation, ConversationMessage message, User author) {
        try {
            if (!Objects.equals(conversation.tenantId(), author.tenantId())) {
                return;
            }
            String authorName = author.displayName() != null && !author.displayName().isBlank()
                    ? author.displayName()
                    : author.username();
            wsHub.sendToUser(author.id(), USER_QUEUE,
                    Map.of(
                            "conversationId", conversation.id(),
                            "type", ConversationType.DIRECT.name(),
                            "title", ConversationDto.SELF_TITLE,
                            "author", authorName,
                            "authorUsername", author.username(),
                            "messageId", message.id(),
                            "mention", true,
                            "preview", preview(message.bodyMarkdown())));
        } catch (RuntimeException e) {
            log.warn("Could not publish self-DM alert for conversation {}", conversation.id(), e);
        }
    }

    private static Set<String> lowercased(@Nullable Collection<String> in) {
        if (in == null || in.isEmpty()) return Set.of();
        var out = new HashSet<String>(in.size());
        for (String s : in) {
            if (s != null) out.add(s.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private static String preview(@Nullable String body) {
        if (body == null) return "";
        String flat = WHITESPACE.matcher(body).replaceAll(" ").trim();
        return flat.length() > PREVIEW_CHARS ? flat.substring(0, PREVIEW_CHARS - 1) + "…" : flat;
    }
}
