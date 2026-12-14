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

package ai.intellistream.chat.security;

import ai.intellistream.chat.attachments.AttachmentBytes;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.security.Principal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Pins {@link CurrentUser#uploadCapBytes}: ordinary users have no per-file cap
 * ({@link AttachmentBytes#NO_PER_FILE_CAP}, non-negative so {@code StorageQuotaService} still
 * meters their total quota), while admins and accounts with an explicit negative
 * {@code chat_max_upload_bytes} claim receive the negative exemption sentinel.
 */
class CurrentUserUploadCapTest {

    private final CurrentUser currentUser = new CurrentUser(mock(UserService.class), mock(UserRepository.class));

    @Test
    void ordinaryOidcUserHasNoPerFileCapWithoutBypassingTotalQuota() {
        var auth = oidcAuth("alice", Map.of(), "ROLE_USER");

        long cap = currentUser.uploadCapBytes(auth);

        assertThat(cap).isEqualTo(AttachmentBytes.NO_PER_FILE_CAP);
        assertThat(cap).isNotNegative();
    }

    @Test
    void ordinaryJwtUserHasNoPerFileCapWithoutBypassingTotalQuota() {
        var auth = jwtAuth("alice", Map.of(), "ROLE_USER");

        long cap = currentUser.uploadCapBytes(auth);

        assertThat(cap).isEqualTo(AttachmentBytes.NO_PER_FILE_CAP);
        assertThat(cap).isNotNegative();
    }

    @Test
    void adminGetsUnlimitedExemptionSentinel() {
        var oidcAdmin = oidcAuth("root", Map.of(), "ROLE_USER", "ROLE_ADMIN");
        var jwtAdmin = jwtAuth("root", Map.of("chat_max_upload_bytes", 1024L), "ROLE_ADMIN");

        assertThat(currentUser.uploadCapBytes(oidcAdmin)).isEqualTo(AttachmentBytes.UNLIMITED);
        assertThat(currentUser.uploadCapBytes(jwtAdmin)).isEqualTo(AttachmentBytes.UNLIMITED);
    }

    @Test
    void positiveClaimIsHonouredForBothNumberAndStringForms() {
        var numericClaim = oidcAuth("alice", Map.of("chat_max_upload_bytes", 10_485_760L), "ROLE_USER");
        var stringClaim = jwtAuth("alice", Map.of("chat_max_upload_bytes", "20971520"), "ROLE_USER");

        assertThat(currentUser.uploadCapBytes(numericClaim)).isEqualTo(10_485_760L);
        assertThat(currentUser.uploadCapBytes(stringClaim)).isEqualTo(20_971_520L);
    }

    @Test
    void negativeClaimGrantsUnlimitedExemption() {
        var oidcUnlimited = oidcAuth("vip", Map.of("chat_max_upload_bytes", -1L), "ROLE_USER");
        var jwtUnlimited = jwtAuth("vip", Map.of("chat_max_upload_bytes", "-5"), "ROLE_USER");

        assertThat(currentUser.uploadCapBytes(oidcUnlimited)).isEqualTo(-1L);
        assertThat(currentUser.uploadCapBytes(jwtUnlimited)).isEqualTo(-5L);
    }

    @Test
    void nonNumericClaimFallsBackToNoPerFileCap() {
        var auth = jwtAuth("alice", Map.of("chat_max_upload_bytes", "not-a-number"), "ROLE_USER");

        assertThat(currentUser.uploadCapBytes(auth)).isEqualTo(AttachmentBytes.NO_PER_FILE_CAP);
    }

    @Test
    void personalApiKeyGetsFiniteDefaultCap() {
        var apiKey = new ApiKeyAuthenticationToken(42L, "sub-alice", "alice", 7L);

        assertThat(currentUser.uploadCapBytes(apiKey)).isEqualTo(AttachmentBytes.DEFAULT_MAX_BYTES);
    }

    @Test
    void unknownPrincipalFallsBackToNoPerFileCap() {
        Principal bare = () -> "alice";
        var nullPrincipal = new UsernamePasswordAuthenticationToken(null, "n/a",
                AuthorityUtils.createAuthorityList("ROLE_USER"));

        assertThat(currentUser.uploadCapBytes(null)).isEqualTo(AttachmentBytes.NO_PER_FILE_CAP);
        assertThat(currentUser.uploadCapBytes(bare)).isEqualTo(AttachmentBytes.NO_PER_FILE_CAP);
        assertThat(currentUser.uploadCapBytes(nullPrincipal)).isEqualTo(AttachmentBytes.NO_PER_FILE_CAP);
    }

    private static OAuth2AuthenticationToken oidcAuth(String sub, Map<String, Object> extraClaims, String... roles) {
        var claims = new HashMap<String, Object>();
        claims.put("sub", sub);
        claims.put("preferred_username", sub);
        claims.putAll(extraClaims);
        var now = Instant.now();
        var idToken = new OidcIdToken("token-val", now, now.plusSeconds(300), claims);
        var authorities = AuthorityUtils.createAuthorityList(roles);
        var user = new DefaultOidcUser(authorities, idToken);
        return new OAuth2AuthenticationToken(user, authorities, "keycloak");
    }

    private static JwtAuthenticationToken jwtAuth(String sub, Map<String, Object> extraClaims, String... roles) {
        var claims = new HashMap<String, Object>();
        claims.put("sub", sub);
        claims.put("preferred_username", sub);
        claims.putAll(extraClaims);
        var now = Instant.now();
        var jwt = new Jwt("token-val", now, now.plusSeconds(300), Map.of("alg", "RS256"), claims);
        return new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList(roles));
    }
}
