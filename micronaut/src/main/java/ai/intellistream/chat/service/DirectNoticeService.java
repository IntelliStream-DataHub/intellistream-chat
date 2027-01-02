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

import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.TransactionStatus;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.util.Map;

/**
 * Delivers application-generated notices (e.g. fired reminders, secret-opened receipts) as a
 * direct message and broadcasts them strictly after the surrounding transaction commits.
 */
@Singleton
public class DirectNoticeService {

    private static final Logger log = LoggerFactory.getLogger(DirectNoticeService.class);
    private static final int PREVIEW_CHARS = 200;

    private final ConversationService conversations;
    private final MarkdownRenderer markdown;
    private final WsHub wsHub;
    private final SynchronousTransactionManager<Connection> txManager;

    public DirectNoticeService(ConversationService conversations,
                               MarkdownRenderer markdown,
                               WsHub wsHub,
                               SynchronousTransactionManager<Connection> txManager) {
        this.conversations = conversations;
        this.markdown = markdown;
        this.wsHub = wsHub;
        this.txManager = txManager;
    }

    public ConversationMessage deliver(User author, User recipient, String body) {
        return deliver(author, recipient, body, null);
    }

    public ConversationMessage deliver(User author, User recipient, String body,
                                       @Nullable TransactionStatus<?> outerTx) {
        if (outerTx != null) {
            return deliverInTx(outerTx, author, recipient, body);
        }
        return txManager.executeWrite(status -> deliverInTx(status, author, recipient, body));
    }

    private ConversationMessage deliverInTx(TransactionStatus<?> status, User author, User recipient, String body) {
        var conversation = conversations.directBetween(author, recipient);
        var saved = conversations.post(conversation, author, body);
        var dto = ConversationMessageDto.from(saved, author,
                markdown.renderInConversation(author.tenantId(), saved.bodyMarkdown()));
        String title = recipient.id().equals(author.id())
                ? ConversationDto.SELF_TITLE
                : displayName(author);
        long conversationId = conversation.id();
        long recipientId = recipient.id();
        TxCallbacks.afterCommit(status, () -> publish(conversationId, dto, recipientId, title));
        return saved;
    }

    private void publish(long conversationId, ConversationMessageDto dto, long recipientId, String title) {
        try {
            wsHub.broadcast("/topic/conversations/" + conversationId, dto);
        } catch (RuntimeException e) {
            log.warn("Could not broadcast direct notice to conversation {}", conversationId, e);
        }
        try {
            wsHub.sendToUser(recipientId, "/user/queue/conversation-alerts",
                    Map.of(
                            "conversationId", conversationId,
                            "type", "DIRECT",
                            "title", title,
                            "author", dto.authorDisplayName() == null ? dto.authorUsername() : dto.authorDisplayName(),
                            "authorUsername", dto.authorUsername(),
                            "messageId", dto.id(),
                            "preview", preview(dto.bodyMarkdown())));
        } catch (RuntimeException e) {
            log.warn("Could not alert user {} about direct notice", recipientId, e);
        }
    }

    private static String displayName(User u) {
        return u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName();
    }

    private static String preview(@Nullable String body) {
        if (body == null) return "";
        String oneLine = body.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= PREVIEW_CHARS ? oneLine : oneLine.substring(0, PREVIEW_CHARS - 1) + "…";
    }
}
