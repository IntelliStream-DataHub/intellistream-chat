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

import ai.intellistream.chat.config.SecurityConfig;
import ai.intellistream.chat.domain.ApiKey;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.ApiKeyAuthenticationFilter;
import ai.intellistream.chat.security.ApiKeyAuthenticationToken;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ApiKeyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApiKeyRestControllerTest {

    private ApiKeyService apiKeyService;
    private CurrentUser currentUser;
    private MockMvc mvc;
    private User alice;

    @BeforeEach
    void setUp() {
        apiKeyService = mock(ApiKeyService.class);
        currentUser = mock(CurrentUser.class);
        alice = new User("kc-alice", "alice", "alice@example.com", "Alice");
        ReflectionTestUtils.setField(alice, "id", 10L);
        when(currentUser.resolve(any(Principal.class))).thenReturn(alice);

        var controller = new ApiKeyRestController(apiKeyService, currentUser, new RateLimiter());
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private static Principal browserSessionPrincipal() {
        return () -> "alice";
    }

    @Test
    void createListAndRevokeHappyPaths() throws Exception {
        var now = Instant.now();
        var entity = new ApiKey(alice, "Claude agent", "ichat_123456", "a".repeat(64),
                now, now.plus(Duration.ofDays(7)));
        ReflectionTestUtils.setField(entity, "id", 5L);
        when(apiKeyService.create(alice, "Claude agent", 7))
                .thenReturn(new ApiKeyService.CreatedKey(entity, "ichat_123456secret"));
        when(apiKeyService.listForUser(alice)).thenReturn(List.of(entity));

        mvc.perform(post("/api/profile/api-keys")
                        .principal(browserSessionPrincipal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Claude agent\",\"expiryDays\":7}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.token").value("ichat_123456secret"))
                .andExpect(jsonPath("$.key.name").value("Claude agent"))
                .andExpect(jsonPath("$.key.status").value("ACTIVE"));

        mvc.perform(get("/api/profile/api-keys").principal(browserSessionPrincipal()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$[0].keyPrefix").value("ichat_123456"));

        mvc.perform(delete("/api/profile/api-keys/5").principal(browserSessionPrincipal()))
                .andExpect(status().isNoContent());
        verify(apiKeyService).revoke(alice, 5L);
    }

    @Test
    void apiKeyPrincipalCannotManageApiKeys() throws Exception {
        var keyAuth = new ApiKeyAuthenticationToken(10L, "kc-alice", "alice", 5L);

        mvc.perform(get("/api/profile/api-keys").principal(keyAuth))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/profile/api-keys")
                        .principal(keyAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Escalation\",\"expiryDays\":30}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/profile/api-keys/5").principal(keyAuth))
                .andExpect(status().isForbidden());

        verifyNoInteractions(apiKeyService);
    }

    @Test
    void validatesRequiredFieldsOnCreate() throws Exception {
        mvc.perform(post("/api/profile/api-keys")
                        .principal(browserSessionPrincipal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\",\"expiryDays\":7}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/profile/api-keys")
                        .principal(browserSessionPrincipal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Agent\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void filterAuthenticatesValidKeyWithoutAdminRoleAndRejectsMissingOrInvalid() throws Exception {
        var filter = new ApiKeyAuthenticationFilter(apiKeyService);
        when(apiKeyService.isEnabled()).thenReturn(true);

        // Missing Authorization -> 401 JSON + WWW-Authenticate
        var reqMissing = new MockHttpServletRequest("POST", "/mcp");
        var resMissing = new MockHttpServletResponse();
        filter.doFilter(reqMissing, resMissing, new MockFilterChain());
        assertThat(resMissing.getStatus()).isEqualTo(401);
        assertThat(resMissing.getHeader("WWW-Authenticate")).contains("Bearer");

        // Structurally malformed token -> 401 WITHOUT touching @Transactional apiKeyService.authenticate
        var reqMalformed = new MockHttpServletRequest("POST", "/mcp");
        reqMalformed.addHeader("Authorization", "Bearer ichat_short");
        var resMalformed = new MockHttpServletResponse();
        filter.doFilter(reqMalformed, resMalformed, new MockFilterChain());
        assertThat(resMalformed.getStatus()).isEqualTo(401);
        org.mockito.Mockito.verify(apiKeyService, org.mockito.Mockito.never()).authenticate("ichat_short");

        // Invalid key -> 401 JSON
        when(apiKeyService.authenticate("ichat_invalidkeyvalue1234567890")).thenReturn(Optional.empty());
        var reqBad = new MockHttpServletRequest("POST", "/mcp");
        reqBad.addHeader("Authorization", "Bearer ichat_invalidkeyvalue1234567890");
        var resBad = new MockHttpServletResponse();
        filter.doFilter(reqBad, resBad, new MockFilterChain());
        assertThat(resBad.getStatus()).isEqualTo(401);

        // Valid key -> authenticated with ROLE_API_KEY only (NEVER ROLE_ADMIN even if owner is admin)
        alice.setAdmin(true);
        when(apiKeyService.authenticate("ichat_validkeyvalue123456789012345"))
                .thenReturn(Optional.of(new ApiKeyService.AuthenticatedKey(7L, alice)));
        var reqOk = new MockHttpServletRequest("POST", "/mcp");
        reqOk.addHeader("Authorization", "Bearer ichat_validkeyvalue123456789012345");
        var resOk = new MockHttpServletResponse();
        var seenAuth = new AtomicReference<Object>();
        try {
            filter.doFilter(reqOk, resOk, (r, s) -> seenAuth.set(SecurityContextHolder.getContext().getAuthentication()));
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(resOk.getStatus()).isEqualTo(200);
        assertThat(seenAuth.get()).isInstanceOf(ApiKeyAuthenticationToken.class);
        var tok = (ApiKeyAuthenticationToken) seenAuth.get();
        assertThat(tok.getAuthorities())
                .extracting(Object::toString)
                .containsExactly("ROLE_API_KEY")
                .doesNotContain("ROLE_ADMIN");

        // API key upload cap stays finite (50 MiB) so StorageQuotaService meters API-key uploads.
        var realCurrentUser = new CurrentUser(null, null);
        assertThat(realCurrentUser.uploadCapBytes(tok))
                .isEqualTo(ai.intellistream.chat.attachments.AttachmentBytes.DEFAULT_MAX_BYTES);

        // Repeated invalid API key attempts from one IP are rate-limited (429) without hitting DB.
        var limitedFilter = new ApiKeyAuthenticationFilter(apiKeyService, new RateLimiter());
        for (int i = 0; i < ApiKeyAuthenticationFilter.MAX_INVALID_PER_MINUTE; i++) {
            var r = new MockHttpServletRequest("POST", "/mcp");
            r.setRemoteAddr("203.0.113.9");
            r.addHeader("Authorization", "Bearer ichat_invalidkeyvalue1234567890");
            var resp = new MockHttpServletResponse();
            limitedFilter.doFilter(r, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
        }
        var blockedReq = new MockHttpServletRequest("POST", "/mcp");
        blockedReq.setRemoteAddr("203.0.113.9");
        blockedReq.addHeader("Authorization", "Bearer ichat_invalidkeyvalue1234567890");
        var blockedRes = new MockHttpServletResponse();
        limitedFilter.doFilter(blockedReq, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);
        assertThat(blockedRes.getHeader("Retry-After")).isEqualTo("60");
    }

    @Test
    void securityConfigMatcherRoutesApiKeysAndUnauthMcpToApiKeyChain() {
        var mcpNoAuth = new MockHttpServletRequest("POST", "/mcp");
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(mcpNoAuth)).isTrue();

        var mcpApiKey = new MockHttpServletRequest("POST", "/mcp");
        mcpApiKey.addHeader("Authorization", "Bearer ichat_abc123456789012345678");
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(mcpApiKey)).isTrue();

        var apiApiKey = new MockHttpServletRequest("POST", "/api/channels/1/messages");
        apiApiKey.addHeader("Authorization", "Bearer ichat_abc123456789012345678");
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(apiApiKey)).isTrue();

        // /admin/** with an API key enters apiKeyFilterChain so it gets 403 JSON (not 302 login).
        var adminApiKey = new MockHttpServletRequest("GET", "/admin/settings");
        adminApiKey.addHeader("Authorization", "Bearer ichat_abc123456789012345678");
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(adminApiKey)).isTrue();

        // Blank Bearer on /api/** stays on JWT resource-server chain (401), not web chain (302).
        var blankBearerApi = new MockHttpServletRequest("GET", "/api/channels");
        blankBearerApi.addHeader("Authorization", "Bearer ");
        assertThat(SecurityConfig.isBearerApiOrWs(blankBearerApi)).isTrue();
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(blankBearerApi)).isFalse();

        // Keycloak JWTs stay on the JWT resource-server chain, not the API-key chain.
        var mcpJwt = new MockHttpServletRequest("POST", "/mcp");
        mcpJwt.addHeader("Authorization", "Bearer eyJhbGciOiJSUzI1NiJ9.body.sig");
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(mcpJwt)).isFalse();
        assertThat(SecurityConfig.isBearerApiOrWs(mcpJwt)).isTrue();

        // Browser /api calls without Authorization stay on the OIDC web chain.
        var browserApi = new MockHttpServletRequest("GET", "/api/profile/api-keys");
        assertThat(SecurityConfig.isApiKeyOrUnauthMcp(browserApi)).isFalse();
        assertThat(SecurityConfig.isBearerApiOrWs(browserApi)).isFalse();
    }

    @Test
    void conversationRestControllerInitializesWithoutAmbiguousMappings() {
        var controller = new ConversationRestController(
                mock(ai.intellistream.chat.service.ConversationService.class),
                mock(ai.intellistream.chat.service.UserService.class),
                mock(CurrentUser.class),
                mock(ai.intellistream.chat.service.MarkdownRenderer.class),
                mock(ai.intellistream.chat.service.ConversationAttachmentService.class),
                mock(ai.intellistream.chat.service.ConversationReactionService.class),
                mock(org.springframework.messaging.simp.SimpMessagingTemplate.class),
                new RateLimiter(),
                mock(ai.intellistream.chat.moderation.StorageQuotaService.class),
                mock(ConversationAlertPublisher.class),
                mock(LinkPreviews.class));
        assertThat(MockMvcBuilders.standaloneSetup(controller).build()).isNotNull();
    }
}
