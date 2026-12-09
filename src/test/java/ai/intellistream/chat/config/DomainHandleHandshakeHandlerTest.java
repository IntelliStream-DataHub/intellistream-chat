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
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.security.CurrentUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketHandler;

import java.security.Principal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that WebSocket sessions are named by domain handle, drop heavyweight OIDC/JWT token
 * graphs into a compact {@link DomainHandleHandshakeHandler.StompPrincipal}, and strip
 * {@code permessage-deflate} by default.
 */
class DomainHandleHandshakeHandlerTest {

    private final CurrentUser currentUser = mock(CurrentUser.class);
    private final DomainHandleHandshakeHandler handler = new DomainHandleHandshakeHandler(providerOf(currentUser));

    @SuppressWarnings("unchecked")
    private static ObjectProvider<CurrentUser> providerOf(CurrentUser value) {
        var provider = (ObjectProvider<CurrentUser>) mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    private static final ServerHttpRequest REQUEST = mock(ServerHttpRequest.class);
    private static final WebSocketHandler WS = mock(WebSocketHandler.class);

    private Principal determineUser(Principal sessionPrincipal) {
        when(REQUEST.getPrincipal()).thenReturn(sessionPrincipal);
        return handler.determineUser(REQUEST, WS, new HashMap<>());
    }

    private static UsernamePasswordAuthenticationToken login(String preferredUsername) {
        return new UsernamePasswordAuthenticationToken(preferredUsername, "n/a",
                AuthorityUtils.createAuthorityList("ROLE_USER"));
    }

    private static User user(String handle) {
        return new User("kc-" + handle, handle, handle + "@example.com", "Display " + handle);
    }

    @Test
    void anEmailShapedLoginIsNamedByItsHandle() {
        var auth = login("olav@example.com");
        when(currentUser.resolve(auth)).thenReturn(user("olav"));

        var principal = determineUser(auth);

        assertThat(principal).isInstanceOf(DomainHandleHandshakeHandler.StompPrincipal.class);
        assertThat(principal.getName()).isEqualTo("olav");
    }

    @Test
    void aCollisionSuffixedAccountKeepsItsOwnHandleAndCannotTakeAnothersMessages() {
        var auth = login("bob");
        when(currentUser.resolve(auth)).thenReturn(user("bob-kc1"));

        assertThat(determineUser(auth).getName()).isEqualTo("bob-kc1");
    }

    @Test
    void resolvedSessionDropsHeavyweightAuthAndCarriesCompactPrincipal() {
        var jwt = Jwt.withTokenValue("eyJhbGciOiJub25lIn0.eyJzdWIiOiJrYy1zdWJqZWN0In0.").header("alg", "none")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
                .subject("kc-subject").claim("preferred_username", "olav@example.com").build();
        var auth = new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList("ROLE_USER", "ROLE_ADMIN"));
        var u = user("olav");
        when(currentUser.resolve(any(Authentication.class))).thenReturn(u);

        var attrs = new HashMap<String, Object>();
        when(REQUEST.getPrincipal()).thenReturn(auth);
        var principal = (Authentication) handler.determineUser(REQUEST, WS, attrs);

        assertThat(principal).isInstanceOf(DomainHandleHandshakeHandler.StompPrincipal.class);
        assertThat(principal.getName()).isEqualTo("olav");
        // Compact principal drops credentials, details, and the raw Jwt object.
        assertThat(principal.getCredentials()).isNull();
        assertThat(principal.getDetails()).isNull();
        assertThat(principal.getPrincipal()).isEqualTo("olav");
        assertThat(principal.isAuthenticated()).isTrue();
        assertThat(principal.getAuthorities()).extracting(a -> a.getAuthority())
                .containsExactly("ROLE_ADMIN");
        // Subject and signedInAuthentication still work for CurrentUser.
        assertThat(CurrentUser.subjectOf(principal)).isEqualTo("kc-subject");
        assertThat(CurrentUser.signedInAuthentication(principal)).isSameAs(principal);
        // Resolved User is stashed for StompAuthorizationConfig CONNECT reuse.
        assertThat(attrs.get(StompAuthorizationConfig.SESSION_USER_KEY)).isSameAs(u);
    }

    @Test
    void perMessageDeflateIsFilteredOutByDefaultAndKeptWhenEnabled() {
        var deflate = new WebSocketExtension("permessage-deflate");
        var custom = new WebSocketExtension("x-custom");

        var defaultFiltered = handler.filterRequestedExtensions(
                REQUEST, List.of(deflate, custom), List.of(deflate, custom));
        assertThat(defaultFiltered).extracting(WebSocketExtension::getName).containsExactly("x-custom");

        var enabledHandler = new DomainHandleHandshakeHandler(providerOf(currentUser), true);
        var kept = enabledHandler.filterRequestedExtensions(
                REQUEST, List.of(deflate, custom), List.of(deflate, custom));
        assertThat(kept).extracting(WebSocketExtension::getName)
                .containsExactly("permessage-deflate", "x-custom");
    }

    @Test
    void anUnresolvableOrSuspendedAccountKeepsItsLoginName() {
        var auth = login("banned");
        when(currentUser.resolve(auth)).thenThrow(new AccountSuspendedException("banned"));

        assertThat(determineUser(auth)).isSameAs(auth);
    }

    @Test
    void aRequestWithNoAuthenticationIsUntouched() {
        assertThat(determineUser(null)).isNull();

        Principal plain = () -> "not-an-authentication";
        assertThat(determineUser(plain)).isSameAs(plain);
    }

    @Test
    void currentUserResolveSupportsStompPrincipalAndEnforcesSuspension() {
        var userRepo = mock(ai.intellistream.chat.repository.UserRepository.class);
        var userService = mock(ai.intellistream.chat.service.UserService.class);
        var realCurrentUser = new CurrentUser(userService, userRepo);

        var active = user("alice");
        var suspended = user("mallory");
        suspended.suspend(active, "spam");
        when(userRepo.findBySubject("kc-alice")).thenReturn(java.util.Optional.of(active));
        when(userRepo.findBySubject("kc-mallory")).thenReturn(java.util.Optional.of(suspended));
        when(userRepo.findBySubject("kc-ghost")).thenReturn(java.util.Optional.empty());

        var alicePrincipal = new DomainHandleHandshakeHandler.StompPrincipal("alice", "kc-alice", false);
        assertThat(alicePrincipal.getAuthorities()).isEmpty();
        assertThat(realCurrentUser.resolve(alicePrincipal)).isSameAs(active);

        var malloryPrincipal = new DomainHandleHandshakeHandler.StompPrincipal("mallory", "kc-mallory", false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> realCurrentUser.resolve(malloryPrincipal))
                .isInstanceOf(AccountSuspendedException.class);

        var ghostPrincipal = new DomainHandleHandshakeHandler.StompPrincipal("ghost", "kc-ghost", false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> realCurrentUser.resolve(ghostPrincipal))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void websocketLogoutHandlerClosesSessionsAndSwallowsLookupFailure() {
        var evictor = mock(ai.intellistream.chat.moderation.SuspendedSessionEvictor.class);
        var userRepo = mock(ai.intellistream.chat.repository.UserRepository.class);
        var evictorProvider = (ObjectProvider<ai.intellistream.chat.moderation.SuspendedSessionEvictor>) mock(ObjectProvider.class);
        var repoProvider = (ObjectProvider<ai.intellistream.chat.repository.UserRepository>) mock(ObjectProvider.class);
        when(evictorProvider.getIfAvailable()).thenReturn(evictor);
        when(repoProvider.getIfAvailable()).thenReturn(userRepo);

        var alice = user("alice");
        org.springframework.test.util.ReflectionTestUtils.setField(alice, "id", 42L);
        when(userRepo.findBySubject("kc-alice")).thenReturn(java.util.Optional.of(alice));

        var logoutHandler = SecurityConfig.websocketLogoutHandler(evictorProvider, repoProvider);
        var jwt = Jwt.withTokenValue("t").header("alg", "none")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
                .subject("kc-alice").build();
        var auth = new JwtAuthenticationToken(jwt, List.of());

        logoutHandler.logout(null, null, auth);

        org.mockito.Mockito.verify(evictor).closeAllFor(
                42L, org.springframework.web.socket.CloseStatus.NORMAL.withReason("Logged out"));

        // Transient DB failure must not abort logout.
        when(userRepo.findBySubject("kc-alice")).thenThrow(new RuntimeException("DB down"));
        org.assertj.core.api.Assertions.assertThatCode(() -> logoutHandler.logout(null, null, auth))
                .doesNotThrowAnyException();
    }
}
