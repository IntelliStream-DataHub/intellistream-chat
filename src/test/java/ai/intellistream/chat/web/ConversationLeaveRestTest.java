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
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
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
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /api/conversations/{id}/leave} must answer identically for a signed-in non-member
 * whether {@code id} names a direct message, a group conversation, or nothing at all.
 */
class ConversationLeaveRestTest {

    @Test
    void nonMemberGetsIdentical404ForDirectGroupAndMissingConversation() throws Exception {
        var alice = new User("kc-alice", "alice", "alice@example.test", "Alice");
        var carol = new User("kc-carol", "carol", "carol@example.test", "Carol");
        ReflectionTestUtils.setField(alice, "id", 1L);
        ReflectionTestUtils.setField(carol, "id", 3L);

        var dm = new Conversation(ConversationType.DIRECT, null, "1:2", alice);
        var group = new Conversation(ConversationType.GROUP, "Ops", null, alice);
        ReflectionTestUtils.setField(dm, "id", 10L);
        ReflectionTestUtils.setField(group, "id", 20L);

        var convRepo = mock(ConversationRepository.class);
        var memberRepo = mock(ConversationMemberRepository.class);
        when(convRepo.findById(10L)).thenReturn(Optional.of(dm));
        when(convRepo.findById(20L)).thenReturn(Optional.of(group));
        when(convRepo.findById(30L)).thenReturn(Optional.empty());
        when(memberRepo.findByConversationAndUser(dm, carol)).thenReturn(Optional.empty());
        when(memberRepo.findByConversationAndUser(group, carol)).thenReturn(Optional.empty());
        when(memberRepo.findByConversationAndUser(dm, alice))
                .thenReturn(Optional.of(new ConversationMember(dm, alice)));

        var service = new ConversationService(convRepo, memberRepo,
                mock(ConversationMessageRepository.class), mock(MessageIndexService.class), null);

        var currentUser = mock(CurrentUser.class);
        when(currentUser.resolve(any(Principal.class))).thenAnswer(inv -> {
            Principal p = inv.getArgument(0);
            return "alice".equals(p.getName()) ? alice : carol;
        });

        var controller = new ConversationRestController(
                service, mock(UserService.class), currentUser, mock(MarkdownRenderer.class),
                mock(ConversationAttachmentService.class), mock(ConversationReactionService.class),
                mock(SimpMessagingTemplate.class), new RateLimiter(), mock(StorageQuotaService.class),
                mock(ConversationAlertPublisher.class), mock(LinkPreviews.class));

        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        Principal asCarol = () -> "carol";
        for (long id : new long[] { 10L, 20L, 30L }) {
            mvc.perform(post("/api/conversations/{id}/leave", id).principal(asCarol))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("not_found"))
                    .andExpect(jsonPath("$.message").value("Not found."));
        }

        // A real participant of a DIRECT conversation still gets the 400 guidance.
        Principal asAlice = () -> "alice";
        mvc.perform(post("/api/conversations/10/leave").principal(asAlice))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"))
                .andExpect(jsonPath("$.message").value("A direct message can't be left — close it instead."));
    }
}
