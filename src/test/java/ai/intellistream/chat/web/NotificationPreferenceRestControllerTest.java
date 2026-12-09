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
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.NotificationPreferenceService;
import ai.intellistream.chat.web.dto.EmailNotifyDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NotificationPreferenceRestControllerTest {

    private NotificationPreferenceService preferences;
    private ChannelService channelService;
    private CurrentUser currentUser;
    private MockMvc mvc;
    private User alice;
    private Channel general;

    @BeforeEach
    void setUp() {
        preferences = mock(NotificationPreferenceService.class);
        channelService = mock(ChannelService.class);
        var conversationService = mock(ConversationService.class);
        currentUser = mock(CurrentUser.class);
        alice = mock(User.class);
        general = mock(Channel.class);
        when(currentUser.resolve(any(Principal.class))).thenReturn(alice);
        when(channelService.requireById(42L)).thenReturn(general);

        var controller = new NotificationPreferenceRestController(
                preferences, channelService, conversationService, currentUser);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private static Principal principal() {
        return () -> "alice";
    }

    @Test
    void channelAndProfileEmailNotifyHappyPaths() throws Exception {
        var dto = new EmailNotifyDto(true, 10, 90, true, 10, 90, 15, 120, true);
        when(preferences.emailFor(general, alice)).thenReturn(dto);
        when(preferences.setEmailFor(general, alice, true, 10, 90)).thenReturn(dto);
        when(preferences.accountEmailDefault(alice)).thenReturn(dto);
        when(preferences.setAccountEmailDefault(alice, false, 30, 180)).thenReturn(dto);

        mvc.perform(get("/api/channels/42/email-notify").principal(principal()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveDelayMinutes").value(10))
                .andExpect(jsonPath("$.mailConfigured").value(true));

        mvc.perform(put("/api/channels/42/email-notify")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"delayMinutes\":10,\"repeatMinutes\":90}"))
                .andExpect(status().isOk());
        verify(preferences).setEmailFor(general, alice, true, 10, 90);

        mvc.perform(get("/api/profile/email-notify-default").principal(principal()))
                .andExpect(status().isOk());

        mvc.perform(put("/api/profile/email-notify-default")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"delayMinutes\":30,\"repeatMinutes\":180}"))
                .andExpect(status().isOk());
        verify(preferences).setAccountEmailDefault(alice, false, 30, 180);
    }

    @Test
    void rejectsInvalidPayloadsWith400() throws Exception {
        // Account default requires explicit non-null enabled boolean.
        mvc.perform(put("/api/profile/email-notify-default")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"delayMinutes\":15}"))
                .andExpect(status().isBadRequest());

        // Out-of-range delay/repeat minutes (outside 1..1440) rejected by Bean Validation.
        mvc.perform(put("/api/profile/email-notify-default")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"delayMinutes\":0,\"repeatMinutes\":120}"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/channels/42/email-notify")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"delayMinutes\":1441,\"repeatMinutes\":60}"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/channels/42/email-notify")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"delayMinutes\":15,\"repeatMinutes\":0}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(preferences);
    }

    @Test
    void mapsNonMemberTo403AndUnknownChannelTo404() throws Exception {
        when(preferences.emailFor(general, alice))
                .thenThrow(new AccessDeniedException("Not a member"));
        when(channelService.requireById(999L))
                .thenThrow(new ResourceNotFoundException("Channel not found"));

        mvc.perform(get("/api/channels/42/email-notify").principal(principal()))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/channels/999/email-notify").principal(principal()))
                .andExpect(status().isNotFound());
    }
}
