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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationAttachment;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.ConversationRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ConversationAttachmentService;
import ai.intellistream.chat.service.ConversationReactionService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The DM half of the credit-back. Locking, attachment capture, quota crediting, and after-commit
 * file reaping all live inside {@link ConversationService#deleteMessage} so concurrent DM deletes
 * and file-manager deletes serialize cleanly and never double-credit {@code user_storage}.
 */
class ConversationDeleteCreditTest {

    private ConversationMessageRepository messageRepo;
    private ConversationMemberRepository memberRepo;
    private ConversationAttachmentRepository attachmentRepo;
    private ConversationAttachmentService attachments;
    private StorageQuotaService quotas;
    private ConversationService service;
    private ConversationRestController controller;

    private final User alice = user(1L, "alice");
    private final User bob = user(2L, "bob");
    private final Principal principal = mock(Principal.class);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        org.mockito.Mockito.doAnswer(inv -> {
            if (bean != null) ((Consumer<T>) inv.getArgument(0)).accept(bean);
            return null;
        }).when(provider).ifAvailable(any());
        return provider;
    }

    @BeforeEach
    void setUp() {
        messageRepo = mock(ConversationMessageRepository.class);
        memberRepo = mock(ConversationMemberRepository.class);
        attachmentRepo = mock(ConversationAttachmentRepository.class);
        attachments = mock(ConversationAttachmentService.class);
        quotas = mock(StorageQuotaService.class);
        service = new ConversationService(
                mock(ConversationRepository.class), memberRepo, messageRepo,
                mock(MessageIndexService.class), providerOf(null), providerOf(null),
                attachmentRepo, providerOf(attachments), quotas);

        var currentUser = mock(CurrentUser.class);
        when(currentUser.resolve(principal)).thenReturn(alice);
        controller = new ConversationRestController(service, mock(UserService.class),
                currentUser, mock(MarkdownRenderer.class), attachments,
                mock(ConversationReactionService.class), mock(SimpMessagingTemplate.class),
                new RateLimiter(), quotas,
                mock(ai.intellistream.chat.web.ConversationAlertPublisher.class),
                mock(LinkPreviews.class, inv -> inv.getArguments().length > 0 ? inv.getArgument(0) : null));
    }

    @Test
    void deletingADirectMessageLocksRowsCreditsItsUploaderAndReapsFiles() {
        dmWithAttachments(alice, 300L, 200L);

        controller.deleteMessage(5L, principal);

        verify(quotas).releaseAll(Map.of(1L, 500L));
        verify(attachments).deleteFiles(List.of("key-0", "key-1"));
        var ordered = inOrder(messageRepo, attachmentRepo, quotas);
        ordered.verify(messageRepo).findByIdForUpdate(5L);
        ordered.verify(messageRepo).lockReplyIdsByParentId(5L);
        ordered.verify(attachmentRepo).lockByMessageIds(List.of(5L));
        ordered.verify(attachmentRepo).findByMessageIdsWithAuthor(List.of(5L));
        ordered.verify(messageRepo).deleteByIdIn(List.of(5L));
        ordered.verify(quotas).releaseAll(Map.of(1L, 500L));
    }

    @Test
    void aRefusedDeleteCreditsNothingAndTouchesNoFiles() {
        dmWithAttachments(bob, 300L);

        assertThatThrownBy(() -> controller.deleteMessage(5L, principal))
                .isInstanceOf(AccessDeniedException.class);

        verify(quotas, never()).releaseAll(any());
        verify(attachments, never()).deleteFiles(any());
        verify(messageRepo, never()).deleteByIdIn(any());
    }

    @Test
    void deletingAThreadParentLocksAndCreditsReplyAttachmentsToo() {
        var conversation = new Conversation(ConversationType.DIRECT, null, "1:2", alice);
        ReflectionTestUtils.setField(conversation, "id", 9L);
        var parent = new ConversationMessage(conversation, alice, "parent");
        ReflectionTestUtils.setField(parent, "id", 5L);
        var reply = new ConversationMessage(conversation, bob, "reply", parent);
        ReflectionTestUtils.setField(reply, "id", 6L);

        var parentAtt = new ConversationAttachment(parent, "p.bin", "application/octet-stream", 300L, "p-key");
        var replyAtt = new ConversationAttachment(reply, "r.bin", "application/octet-stream", 450L, "r-key");

        when(messageRepo.findByIdForUpdate(5L)).thenReturn(Optional.of(parent));
        when(messageRepo.findByIdWithAuthor(5L)).thenReturn(Optional.of(parent));
        when(memberRepo.existsByConversationAndUser(conversation, alice)).thenReturn(true);
        when(messageRepo.lockReplyIdsByParentId(5L)).thenReturn(List.of(6L));
        when(attachmentRepo.findByMessageIdsWithAuthor(List.of(5L, 6L)))
                .thenReturn(List.of(parentAtt, replyAtt));

        controller.deleteMessage(5L, principal);

        verify(attachmentRepo).lockByMessageIds(List.of(5L, 6L));
        verify(messageRepo).deleteByIdIn(List.of(5L, 6L));
        verify(quotas).releaseAll(Map.of(1L, 300L, 2L, 450L));
        verify(attachments).deleteFiles(List.of("p-key", "r-key"));
    }

    @Test
    void deleteMessageFailsFastBeforeLockingWhenDependenciesAreMissing() {
        var missingAttachments = new ConversationService(
                mock(ConversationRepository.class), memberRepo, messageRepo,
                mock(MessageIndexService.class), providerOf(null), providerOf(null),
                null, providerOf(attachments), quotas);
        var missingQuotas = new ConversationService(
                mock(ConversationRepository.class), memberRepo, messageRepo,
                mock(MessageIndexService.class), providerOf(null), providerOf(null),
                attachmentRepo, providerOf(attachments), null);

        for (var miswired : List.of(missingAttachments, missingQuotas)) {
            assertThatThrownBy(() -> miswired.deleteMessage(5L, alice))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("requires attachmentRepo and quotas");
        }

        verify(messageRepo, never()).findByIdForUpdate(any());
    }

    @Test
    void conversationRestControllerInitializesWithoutAmbiguousMappings() {
        org.assertj.core.api.Assertions.assertThat(
                org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build())
                .isNotNull();
    }

    // ------------------------------------------------------------------ helpers

    private void dmWithAttachments(User author, long... sizes) {
        var conversation = new Conversation(ConversationType.DIRECT, null, "1:2", alice);
        ReflectionTestUtils.setField(conversation, "id", 9L);
        var message = new ConversationMessage(conversation, author, "here you go");
        ReflectionTestUtils.setField(message, "id", 5L);
        var rows = new java.util.ArrayList<ConversationAttachment>();
        for (int i = 0; i < sizes.length; i++) {
            rows.add(new ConversationAttachment(message, "f" + i + ".bin",
                    "application/octet-stream", sizes[i], "key-" + i));
        }
        when(messageRepo.findByIdForUpdate(5L)).thenReturn(Optional.of(message));
        when(messageRepo.findByIdWithAuthor(5L)).thenReturn(Optional.of(message));
        when(memberRepo.existsByConversationAndUser(conversation, alice)).thenReturn(true);
        when(messageRepo.lockReplyIdsByParentId(5L)).thenReturn(List.of());
        when(attachmentRepo.findByMessageIdsWithAuthor(List.of(5L))).thenReturn(rows);
    }

    private static User user(long id, String username) {
        var user = new User("sub-" + username, username, username + "@example.test", username);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}
