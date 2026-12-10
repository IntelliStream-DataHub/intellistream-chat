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

package ai.intellistream.chat.config;

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.SuspensionEnforcementFilter;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.security.ApiKeyAuthenticationFilter;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ApiKeyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import javax.sql.DataSource;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end MockMvc tests exercising the real three-chain {@link SecurityConfig} wiring
 * ({@code apiKeyFilterChain}, {@code apiFilterChain}, {@code webFilterChain}) with
 * {@link ApiKeyAuthenticationFilter} and {@link SuspensionEnforcementFilter} active.
 */
@SpringJUnitWebConfig(ApiKeySecurityChainTest.Harness.class)
@TestPropertySource(properties = "spring.security.oauth2.client.provider.keycloak.issuer-uri=http://keycloak.test/realms/ichat")
class ApiKeySecurityChainTest {

    private static final String VALID_KEY = "ichat_validtestkey0123456789abcdef";
    private static final String SUSPENDED_KEY = "ichat_suspendedkey0123456789abcdef";
    private static final String SUSPENDED_DB_KEY = "ichat_suspendeddbk0123456789abcdef";
    private static final String INVALID_KEY = "ichat_unknownkey000000000000000000";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, StubRoutes.class})
    static class Harness {

        @Bean
        ClientRegistrationRepository clientRegistrationRepository() {
            return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("keycloak")
                    .clientId("ichat-client")
                    .clientSecret("test-secret")
                    .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                    .scope("openid")
                    .authorizationUri("http://keycloak.test/realms/ichat/protocol/openid-connect/auth")
                    .tokenUri("http://keycloak.test/realms/ichat/protocol/openid-connect/token")
                    .jwkSetUri("http://keycloak.test/realms/ichat/protocol/openid-connect/certs")
                    .userInfoUri("http://keycloak.test/realms/ichat/protocol/openid-connect/userinfo")
                    .userNameAttributeName("preferred_username")
                    .build());
        }

        @Bean
        JwtDecoder jwtDecoder() {
            var validJwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("valid-jwt")
                    .header("alg", "RS256")
                    .subject("kc-alice")
                    .claim("preferred_username", "alice")
                    .build();
            return token -> {
                if ("valid-jwt".equals(token)) {
                    return validJwt;
                }
                throw new org.springframework.security.oauth2.jwt.BadJwtException("invalid");
            };
        }

        @Bean
        SuspensionRegistry suspensionRegistry() {
            return new SuspensionRegistry(mock(DataSource.class));
        }

        @Bean
        SuspensionEnforcementFilter suspensionEnforcementFilter(SuspensionRegistry registry) {
            return new SuspensionEnforcementFilter(registry);
        }

        @Bean
        ApiKeyService apiKeyService() {
            return mock(ApiKeyService.class);
        }

        @Bean
        RateLimiter rateLimiter() {
            return new RateLimiter();
        }

        @Bean
        ApiKeyAuthenticationFilter apiKeyAuthenticationFilter(ApiKeyService apiKeyService, RateLimiter rateLimiter) {
            return new ApiKeyAuthenticationFilter(apiKeyService, rateLimiter);
        }
    }

    @RestController
    static class StubRoutes {
        @PostMapping("/mcp") String mcp() { return "mcp-ok"; }
        @GetMapping("/api/channels") String channels() { return "channels-ok"; }
        @PostMapping("/api/channels/1/messages") String postMessage() { return "posted"; }
        @GetMapping("/api/profile/api-keys") String listKeys() { return "keys-list"; }
        @PostMapping("/api/profile/api-keys") String createKey() { return "key-created"; }
        @DeleteMapping("/api/profile/api-keys/1") String revokeKey() { return "key-revoked"; }
        @GetMapping("/ws") String ws() { return "ws-ok"; }
        @GetMapping("/admin") String adminRoot() { return "admin-ok"; }
        @GetMapping("/admin/settings") String adminSettings() { return "admin-settings"; }
        @GetMapping("/api-docs") String apiDocs() { return "api-docs-ok"; }
        @GetMapping("/openapi.yaml") String openApiYaml() { return "openapi: 3.1.0"; }
    }

    @Autowired WebApplicationContext context;
    @Autowired ApiKeyService apiKeyService;
    @Autowired SuspensionRegistry suspensionRegistry;

    private MockMvc mvc;
    private User alice;
    private User banned;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        alice = new User("kc-alice", "alice", "alice@example.com", "Alice");
        ReflectionTestUtils.setField(alice, "id", 10L);
        alice.setAdmin(true);

        banned = new User("kc-banned", "banned", "banned@example.com", "Banned");
        ReflectionTestUtils.setField(banned, "id", 20L);
        suspensionRegistry.suspend(banned);

        when(apiKeyService.isEnabled()).thenReturn(true);
        when(apiKeyService.verify(VALID_KEY))
                .thenReturn(new ApiKeyService.VerifyResult.Valid(new ApiKeyService.AuthenticatedKey(1L, alice)));
        when(apiKeyService.verify(SUSPENDED_KEY))
                .thenReturn(new ApiKeyService.VerifyResult.Valid(new ApiKeyService.AuthenticatedKey(2L, banned)));
        when(apiKeyService.verify(SUSPENDED_DB_KEY))
                .thenReturn(new ApiKeyService.VerifyResult.Suspended(banned));
        when(apiKeyService.verify(INVALID_KEY))
                .thenReturn(ApiKeyService.VerifyResult.INVALID);
    }

    @Test
    void unauthenticatedAndInvalidMcpRequestsReturn401Json() throws Exception {
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.containsString("Bearer")))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("unauthorized"));

        mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer " + INVALID_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        mvc.perform(get("/api/channels").header("Authorization", "Bearer " + INVALID_KEY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));
    }

    @Test
    void validApiKeyAccessesMcpAndApiWithoutCsrf() throws Exception {
        mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer " + VALID_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(content().string("mcp-ok"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(res -> org.assertj.core.api.Assertions.assertThat(res.getRequest().getSession(false)).isNull());

        mvc.perform(get("/api/channels").header("Authorization", "Bearer " + VALID_KEY))
                .andExpect(status().isOk())
                .andExpect(content().string("channels-ok"));

        mvc.perform(post("/api/channels/1/messages")
                        .header("Authorization", "Bearer " + VALID_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(content().string("posted"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(res -> org.assertj.core.api.Assertions.assertThat(res.getRequest().getSession(false)).isNull());

        // Valid Bearer JWT POST hits apiFilterChain without CSRF (200 OK) and stays stateless;
        // invalid Bearer JWT fails with 401 (never 403 Invalid CSRF).
        mvc.perform(post("/api/channels/1/messages")
                        .header("Authorization", "Bearer valid-jwt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(content().string("posted"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(res -> org.assertj.core.api.Assertions.assertThat(res.getRequest().getSession(false)).isNull());

        mvc.perform(post("/api/channels/1/messages")
                        .header("Authorization", "Bearer not-a-real-jwt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(res -> org.assertj.core.api.Assertions.assertThat(res.getRequest().getSession(false)).isNull());
    }

    @Test
    void validApiKeyIsExplicitlyDeniedWith403JsonOnKeyManagementWebsocketAndAdmin() throws Exception {
        // Key management endpoints must refuse API keys with 403 JSON (not 401 and not 200).
        mvc.perform(get("/api/profile/api-keys").header("Authorization", "Bearer " + VALID_KEY))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("forbidden"));
        mvc.perform(post("/api/profile/api-keys")
                        .header("Authorization", "Bearer " + VALID_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
        mvc.perform(delete("/api/profile/api-keys/1").header("Authorization", "Bearer " + VALID_KEY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));

        // WebSocket handshake is denied for API keys.
        mvc.perform(get("/ws").header("Authorization", "Bearer " + VALID_KEY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));

        // Admin routes are denied with 403 JSON even when the key owner has User.isAdmin() == true.
        mvc.perform(get("/admin").header("Authorization", "Bearer " + VALID_KEY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
        mvc.perform(get("/admin/settings").header("Authorization", "Bearer " + VALID_KEY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
    }

    @Test
    void suspendedUserApiKeyIsRefusedBySuspensionFilterWith403Json() throws Exception {
        mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer " + SUSPENDED_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("account_suspended"));

        mvc.perform(get("/api/channels").header("Authorization", "Bearer " + SUSPENDED_KEY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("account_suspended"));

        // DB-detected suspension (ApiKeyService.VerifyResult.Suspended) also returns 403 account_suspended
        // rather than 401 invalid_token.
        mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer " + SUSPENDED_DB_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("account_suspended"));
    }

    @Test
    void browserSessionKeyManagementStillRequiresCsrfAndBlankBearerApiReturns401() throws Exception {
        mvc.perform(post("/api/profile/api-keys")
                        .with(user("alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/profile/api-keys")
                        .with(user("alice"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(content().string("key-created"));

        // Blank "Authorization: Bearer " on /api/** stays on apiFilterChain (401), not web chain (302).
        mvc.perform(get("/api/channels").header("Authorization", "Bearer "))
                .andExpect(status().isUnauthorized());

        // Interactive API docs and OpenAPI spec are publicly reachable on GET and HEAD with strict
        // CSP, while mutating methods remain protected.
        mvc.perform(get("/api-docs"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("script-src 'self';")))
                .andExpect(header().string("X-Frame-Options", "DENY"));
        mvc.perform(head("/api-docs"))
                .andExpect(status().isOk());
        mvc.perform(get("/openapi.yaml"))
                .andExpect(status().isOk())
                .andExpect(content().string("openapi: 3.1.0"));
        mvc.perform(head("/openapi.yaml"))
                .andExpect(status().isOk());
        mvc.perform(post("/api-docs"))
                .andExpect(status().isForbidden());
    }
}
