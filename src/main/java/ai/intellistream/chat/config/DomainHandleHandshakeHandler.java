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

import ai.intellistream.chat.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

import java.io.Serial;
import java.security.Principal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Names a WebSocket session after the domain handle, drops heavyweight OIDC/JWT token graphs from
 * long-lived sockets, and disables {@code permessage-deflate} by default to keep per-connection
 * memory flat at scale.
 *
 * <p>Spring routes {@code /user/**} destinations by the <em>name of the session's principal</em>:
 * {@code convertAndSendToUser("alice", "/queue/calls", …)} is delivered to the sessions whose
 * principal is called {@code alice}, and to nothing else. Without this handler the principal is the
 * one the HTTP session carries, whose name is Keycloak's {@code preferred_username} — the login.
 * Every sender in this application, however, addresses people by the domain handle
 * ({@code User.username}), which {@code UserService.sanitizeUsername} derives from that login: the
 * local part of an email-shaped one, collision-suffixed when taken.
 *
 * <p><b>Memory hygiene:</b> returning the raw {@code OAuth2AuthenticationToken} or wrapping it in a
 * delegating proxy retains the full {@code DefaultOidcUser}, raw JWT string, parsed claims map,
 * {@code OidcUserInfo}, and {@code WebAuthenticationDetails} (~4–10 KB of live heap per socket) for
 * the entire multi-hour lifetime of every WebSocket connection, even though nothing reads those
 * claims again after handshake. Once {@link CurrentUser#resolve} has succeeded here and stashed the
 * domain {@code User} in the session attributes, we replace the session principal with a tiny
 * immutable {@link StompPrincipal} (~40 bytes, shared static authorities) so the OIDC/JWT graph is
 * eligible for GC immediately after the HTTP upgrade completes.
 *
 * <p><b>Native memory hygiene:</b> browsers advertise {@code permessage-deflate} on every upgrade;
 * when negotiated, Tomcat allocates native zlib {@code Inflater}/{@code Deflater} buffers off-heap
 * per socket (~64–256 KB native RAM) and burns CPU compressing small STOMP frames. We reject
 * {@code permessage-deflate} unless explicitly enabled via {@code ichat.ws.compression-enabled=true}.
 */
@Component
public class DomainHandleHandshakeHandler extends DefaultHandshakeHandler {

    private static final Logger log = LoggerFactory.getLogger(DomainHandleHandshakeHandler.class);

    /**
     * Looked up per handshake rather than injected, to break a cycle: this handler is wired into
     * {@code WebSocketConfig}, which the servlet container's factory depends on, while
     * {@code CurrentUser} needs the JPA stack that the same factory has to come up before. Nothing
     * here needs the bean until a socket is actually opened, by which time everything exists.
     */
    private final ObjectProvider<CurrentUser> currentUser;
    private final boolean compressionEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public DomainHandleHandshakeHandler(
            ObjectProvider<CurrentUser> currentUser,
            @Value("${ichat.ws.compression-enabled:false}") boolean compressionEnabled) {
        this.currentUser = currentUser;
        this.compressionEnabled = compressionEnabled;
    }

    public DomainHandleHandshakeHandler(ObjectProvider<CurrentUser> currentUser) {
        this(currentUser, false);
    }

    @Override
    protected List<WebSocketExtension> filterRequestedExtensions(ServerHttpRequest request,
                                                                 List<WebSocketExtension> requestedExtensions,
                                                                 List<WebSocketExtension> supportedExtensions) {
        var filtered = super.filterRequestedExtensions(request, requestedExtensions, supportedExtensions);
        if (compressionEnabled || filtered.isEmpty()) {
            return filtered;
        }
        return filtered.stream()
                .filter(ext -> !"permessage-deflate".equalsIgnoreCase(ext.getName()))
                .toList();
    }

    @Override
    protected Principal determineUser(ServerHttpRequest request, WebSocketHandler wsHandler,
                                      Map<String, Object> attributes) {
        var principal = super.determineUser(request, wsHandler, attributes);
        if (!(principal instanceof Authentication auth)) {
            return principal;
        }
        try {
            var user = currentUser.getObject().resolve(auth);
            if (attributes != null) {
                // Stash the resolved User so StompAuthorizationConfig's CONNECT frame reuses it
                // instead of hitting CurrentUser.resolve() a second time milliseconds later.
                attributes.put(StompAuthorizationConfig.SESSION_USER_KEY, user);
            }
            var subject = CurrentUser.subjectOf(auth);
            if (subject == null) {
                subject = user.getSubject();
            }
            // Derive ROLE_ADMIN strictly from the live Authentication's verified authorities,
            // never from the login-time cached User.isAdmin() column (see ChannelService.isWorkspaceAdmin).
            boolean hasAdminRole = auth.getAuthorities() != null
                    && auth.getAuthorities().stream()
                            .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
            return new StompPrincipal(user.getUsername(), subject, hasAdminRole);
        } catch (RuntimeException e) {
            // A suspended account, or a principal type CurrentUser does not know. Leave the
            // handshake alone: CONNECT resolves the same principal a moment later and refuses it
            // there, which is where that refusal is already handled and logged.
            log.debug("Keeping the login name for a session that could not be resolved: {}", e.toString());
            return principal;
        }
    }

    /**
     * Compact, immutable session principal holding only the identity fields needed on an open
     * WebSocket connection: domain handle (for {@code /user/**} routing), OIDC subject (for
     * fallback resolution and suspension checks), and admin role flag. Deliberately holds no
     * reference to the original OIDC/JWT {@link Authentication} so token graphs are collected
     * right after handshake.
     */
    public static final class StompPrincipal implements Authentication {

        @Serial
        private static final long serialVersionUID = 1L;

        private static final List<GrantedAuthority> NO_AUTHORITIES = List.of();
        private static final List<GrantedAuthority> ADMIN_AUTHORITIES =
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"));

        private final String handle;
        private final String subject;
        private final boolean admin;

        StompPrincipal(String handle, String subject, boolean admin) {
            this.handle = Objects.requireNonNull(handle);
            this.subject = subject;
            this.admin = admin;
        }

        @Override
        public String getName() {
            return handle;
        }

        public String subject() {
            return subject;
        }

        public boolean isAdmin() {
            return admin;
        }

        @Override
        public Collection<? extends GrantedAuthority> getAuthorities() {
            return admin ? ADMIN_AUTHORITIES : NO_AUTHORITIES;
        }

        @Override
        public Object getCredentials() {
            return null;
        }

        @Override
        public Object getDetails() {
            return null;
        }

        @Override
        public Object getPrincipal() {
            return handle;
        }

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public void setAuthenticated(boolean authenticated) throws IllegalArgumentException {
            if (!authenticated) {
                throw new IllegalArgumentException("StompPrincipal is immutable");
            }
        }

        @Override
        public String toString() {
            return "StompPrincipal[" + handle + "]";
        }
    }
}
