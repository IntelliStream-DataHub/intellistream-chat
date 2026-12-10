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

        // Structurally malformed token -> 401 WITHOUT touching @Transactional apiKeyService.verify
        var reqMalformed = new MockHttpServletRequest("POST", "/mcp");
        reqMalformed.addHeader("Authorization", "Bearer ichat_short");
        var resMalformed = new MockHttpServletResponse();
        filter.doFilter(reqMalformed, resMalformed, new MockFilterChain());
        assertThat(resMalformed.getStatus()).isEqualTo(401);
        org.mockito.Mockito.verify(apiKeyService, org.mockito.Mockito.never()).verify("ichat_short");

        // Invalid key -> 401 JSON
        when(apiKeyService.verify("ichat_invalidkeyvalue1234567890")).thenReturn(ApiKeyService.VerifyResult.INVALID);
        var reqBad = new MockHttpServletRequest("POST", "/mcp");
        reqBad.addHeader("Authorization", "Bearer ichat_invalidkeyvalue1234567890");
        var resBad = new MockHttpServletResponse();
        filter.doFilter(reqBad, resBad, new MockFilterChain());
        assertThat(resBad.getStatus()).isEqualTo(401);

        // Suspended owner's active key -> 403 account_suspended (not 401 invalid_token)
        when(apiKeyService.verify("ichat_suspendedkeyvalue123456789"))
                .thenReturn(new ApiKeyService.VerifyResult.Suspended(alice));
        var reqSusp = new MockHttpServletRequest("POST", "/mcp");
        reqSusp.addHeader("Authorization", "Bearer ichat_suspendedkeyvalue123456789");
        var resSusp = new MockHttpServletResponse();
        filter.doFilter(reqSusp, resSusp, new MockFilterChain());
        assertThat(resSusp.getStatus()).isEqualTo(403);
        assertThat(resSusp.getContentAsString()).contains("account_suspended");

        // Valid key -> authenticated with ROLE_API_KEY only (NEVER ROLE_ADMIN even if owner is admin)
        alice.setAdmin(true);
        when(apiKeyService.verify("ichat_validkeyvalue123456789012345"))
                .thenReturn(new ApiKeyService.VerifyResult.Valid(new ApiKeyService.AuthenticatedKey(7L, alice)));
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

        // One broken agent looping on an expired key hits 429 on its own (IP + prefix) bucket
        // WITHOUT blocking other valid keys coming from the exact same office/VPN NAT IP.
        var limitedFilter = new ApiKeyAuthenticationFilter(apiKeyService, new RateLimiter());
        for (int i = 0; i < ApiKeyAuthenticationFilter.MAX_INVALID_PER_MINUTE; i++) {
            var r = new MockHttpServletRequest("POST", "/mcp");
            r.setRemoteAddr("203.0.113.9");
            r.addHeader("Authorization", "Bearer ichat_invalidkeyvalue1234567890");
            var resp = new MockHttpServletResponse();
            limitedFilter.doFilter(r, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
        }
        for (int extra = 0; extra < 150; extra++) {
            var blockedReq = new MockHttpServletRequest("POST", "/mcp");
            blockedReq.setRemoteAddr("203.0.113.9");
            blockedReq.addHeader("Authorization", "Bearer ichat_invalidkeyvalue1234567890");
            var blockedRes = new MockHttpServletResponse();
            limitedFilter.doFilter(blockedReq, blockedRes, new MockFilterChain());
            assertThat(blockedRes.getStatus()).isEqualTo(429);
            assertThat(blockedRes.getHeader("Retry-After")).isEqualTo("60");
        }
        // A different valid key from the exact same NAT IP STILL succeeds!
        var natPeerReq = new MockHttpServletRequest("POST", "/mcp");
        natPeerReq.setRemoteAddr("203.0.113.9");
        natPeerReq.addHeader("Authorization", "Bearer ichat_validkeyvalue123456789012345");
        var natPeerRes = new MockHttpServletResponse();
        try {
            limitedFilter.doFilter(natPeerReq, natPeerRes, new MockFilterChain());
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(natPeerRes.getStatus()).isEqualTo(200);

        // Repeated suspended-account rejections return 403 and NEVER consume invalid-key buckets.
        for (int i = 0; i < 40; i++) {
            var r = new MockHttpServletRequest("POST", "/mcp");
            r.setRemoteAddr("203.0.113.10");
            r.addHeader("Authorization", "Bearer ichat_suspendedkeyvalue123456789");
            var resp = new MockHttpServletResponse();
            limitedFilter.doFilter(r, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(403);
        }
        var afterSuspendedReq = new MockHttpServletRequest("POST", "/mcp");
        afterSuspendedReq.setRemoteAddr("203.0.113.10");
        afterSuspendedReq.addHeader("Authorization", "Bearer ichat_validkeyvalue123456789012345");
        var afterSuspendedRes = new MockHttpServletResponse();
        try {
            limitedFilter.doFilter(afterSuspendedReq, afterSuspendedRes, new MockFilterChain());
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(afterSuspendedRes.getStatus()).isEqualTo(200);

        // Malformed tokens hit their own prefix bucket (429 after 30) WITHOUT charging the shared
        // per-IP bucket: valid keys AND all 120 distinct well-formed invalid slots on the same IP
        // remain completely untouched.
        for (int i = 0; i < ApiKeyAuthenticationFilter.MAX_INVALID_PER_MINUTE; i++) {
            var r = new MockHttpServletRequest("POST", "/mcp");
            r.setRemoteAddr("203.0.113.11");
            r.addHeader("Authorization", "Bearer ichat_bad");
            var resp = new MockHttpServletResponse();
            limitedFilter.doFilter(r, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
        }
        var malBlocked = new MockHttpServletRequest("POST", "/mcp");
        malBlocked.setRemoteAddr("203.0.113.11");
        malBlocked.addHeader("Authorization", "Bearer ichat_bad");
        var malBlockedRes = new MockHttpServletResponse();
        limitedFilter.doFilter(malBlocked, malBlockedRes, new MockFilterChain());
        assertThat(malBlockedRes.getStatus()).isEqualTo(429);

        var validAfterMal = new MockHttpServletRequest("POST", "/mcp");
        validAfterMal.setRemoteAddr("203.0.113.11");
        validAfterMal.addHeader("Authorization", "Bearer ichat_validkeyvalue123456789012345");
        var validAfterMalRes = new MockHttpServletResponse();
        try {
            limitedFilter.doFilter(validAfterMal, validAfterMalRes, new MockFilterChain());
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(validAfterMalRes.getStatus()).isEqualTo(200);

        // Verify all 120 Tier-2 slots on 203.0.113.11 are STILL available (not reduced by the 30 malformed hits),
        // and the 121st hits 429 while leaving another IP 100% unaffected (200).
        when(apiKeyService.verify(org.mockito.ArgumentMatchers.startsWith("ichat_s")))
                .thenReturn(ApiKeyService.VerifyResult.INVALID);
        for (int i = 0; i < ApiKeyAuthenticationFilter.MAX_INVALID_PER_IP_PER_MINUTE; i++) {
            var r = new MockHttpServletRequest("POST", "/mcp");
            r.setRemoteAddr("203.0.113.11");
            r.addHeader("Authorization", "Bearer ichat_s" + String.format("%05d", i) + "0123456789abcdef");
            var resp = new MockHttpServletResponse();
            limitedFilter.doFilter(r, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
        }
        var sprayBlocked = new MockHttpServletRequest("POST", "/mcp");
        sprayBlocked.setRemoteAddr("203.0.113.11");
        sprayBlocked.addHeader("Authorization", "Bearer ichat_s999990123456789abcdef");
        var sprayBlockedRes = new MockHttpServletResponse();
        limitedFilter.doFilter(sprayBlocked, sprayBlockedRes, new MockFilterChain());
        assertThat(sprayBlockedRes.getStatus()).isEqualTo(429);

        var otherIpReq = new MockHttpServletRequest("POST", "/mcp");
        otherIpReq.setRemoteAddr("198.51.100.2");
        otherIpReq.addHeader("Authorization", "Bearer ichat_validkeyvalue123456789012345");
        var otherIpRes = new MockHttpServletResponse();
        try {
            limitedFilter.doFilter(otherIpReq, otherIpRes, new MockFilterChain());
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(otherIpRes.getStatus()).isEqualTo(200);

        // When api-keys.enabled=false, distinct well-formed prefixes from one IP collapse into one
        // ":disabled" bucket (capped at 30/min) instead of allocating unbounded RateLimiter entries.
        var disabledApiKeys = mock(ApiKeyService.class);
        when(disabledApiKeys.isEnabled()).thenReturn(false);
        var disabledFilter = new ApiKeyAuthenticationFilter(disabledApiKeys, new RateLimiter());
        for (int i = 0; i < ApiKeyAuthenticationFilter.MAX_INVALID_PER_MINUTE; i++) {
            var r = new MockHttpServletRequest("POST", "/mcp");
            r.setRemoteAddr("203.0.113.50");
            r.addHeader("Authorization", "Bearer ichat_d" + String.format("%05d", i) + "0123456789abcdef");
            var resp = new MockHttpServletResponse();
            disabledFilter.doFilter(r, resp, new MockFilterChain());
            assertThat(resp.getStatus()).isEqualTo(401);
        }
        var disabledBlocked = new MockHttpServletRequest("POST", "/mcp");
        disabledBlocked.setRemoteAddr("203.0.113.50");
        disabledBlocked.addHeader("Authorization", "Bearer ichat_d999990123456789abcdef");
        var disabledBlockedRes = new MockHttpServletResponse();
        disabledFilter.doFilter(disabledBlocked, disabledBlockedRes, new MockFilterChain());
        assertThat(disabledBlockedRes.getStatus()).isEqualTo(429);
        org.mockito.Mockito.verify(disabledApiKeys, org.mockito.Mockito.never()).verify(any());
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
}
