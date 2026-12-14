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

import ai.intellistream.chat.moderation.SuspensionEnforcementFilter;
import ai.intellistream.chat.security.ApiKeyAuthenticationFilter;
import ai.intellistream.chat.security.KeycloakRolesConverter;
import ai.intellistream.chat.service.ApiKeyService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.servlet.CookieSameSiteSupplier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@Configuration
public class SecurityConfig {

    /**
     * Where an unauthenticated browser is sent: straight into the Keycloak round-trip for the one
     * registration this app has. Also the target of {@code /login} (see {@link LoginRedirectConfig}).
     */
    public static final String LOGIN_URL = "/oauth2/authorization/keycloak";

    /** The one-time-secret calls reachable signed out and exempt from CSRF; see the web chain. */
    static final String[] SECRET_KEY_HOLDER_ROUTES = {"/api/secrets/*/status", "/api/secrets/*/open"};

    /**
     * {@link #SECRET_KEY_HOLDER_ROUTES} as POST-only matchers for the CSRF exemption. The
     * {@code String...} overload of {@code ignoringRequestMatchers} matches every method, which
     * would exempt a DELETE or PUT on the same path too; the exemption is for two calls, not two
     * paths.
     */
    private static RequestMatcher secretKeyHolderPosts() {
        var paths = PathPatternRequestMatcher.withDefaults();
        return new OrRequestMatcher(java.util.Arrays.stream(SECRET_KEY_HOLDER_ROUTES)
                .map(route -> (RequestMatcher) paths.matcher(HttpMethod.POST, route))
                .toList());
    }

    /** Where a browser lands after signing in with nothing else to go back to. */
    static final String DEFAULT_LANDING_PAGE = "/channels";

    /*
     * Cookie {@code Secure} flag is auto-detected per request: both the JSESSIONID and
     * the CSRF cookie inherit {@code request.isSecure()}, which is set to {@code true}
     * whenever an inbound request from a trusted internal proxy carried
     * {@code X-Forwarded-Proto: https}. This is wired by
     * {@code server.forward-headers-strategy: native} in application.yml, which registers
     * Tomcat's {@code RemoteIpValve}. On plain-HTTP local dev the cookies are written without
     * Secure so they round-trip; behind a TLS-terminating proxy they're marked Secure
     * automatically.
     *
     * Why {@code native} instead of {@code framework} ({@code ForwardedHeaderFilter}):
     * (1) {@code RemoteIpValve} only honours {@code X-Forwarded-*} from peers matching
     * {@code server.tomcat.remoteip.internal-proxies} (loopback and private ranges by default)
     * and ignores the RFC 7239 {@code Forwarded} header, so a client outside those ranges
     * cannot choose {@code getRemoteAddr()} or the host in a {@code {baseUrl}} expansion. The
     * default is not a proof against a neighbour: a peer on the same private network that can
     * reach the app directly is trusted like the proxy, so keep the app bound to loopback, or
     * narrow {@code internal-proxies} to the proxy's own address when it is not. (2) A servlet filter wrapper
     * never changes the scheme on Tomcat's underlying {@code Request}, so
     * {@code Request#configureSessionCookie} still saw {@code isSecure() == false} and sent
     * JSESSIONID without {@code Secure} while Spring's CSRF cookie was marked {@code Secure};
     * the valve mutates the container request before the filter chain runs, fixing both.
     *
     * Tomcat session cookie: see {@code Request#configureSessionCookie}, which ORs
     * {@code SessionCookieConfig.isSecure()} with {@code request.isSecure()}. We don't set
     * the config knob, so the OR collapses to per-request.
     *
     * CSRF cookie: see {@link CookieCsrfTokenRepository#saveToken} — when the {@code secure}
     * field is null (we don't set it), the cookie's Secure flag is set from
     * {@code request.isSecure()}.
     */

    /**
     * Personal API key authentication for {@code /api/**} and {@code /mcp} (and unauthenticated
     * {@code /mcp} requests so they receive a 401 JSON error rather than an HTML OIDC redirect).
     *
     * <p>API keys carry {@code ROLE_API_KEY} (never {@code ROLE_ADMIN}), are explicitly refused on
     * {@code /api/profile/api-keys/**} (so a leaked key cannot mint or revoke keys) and on
     * {@code /ws/**}, and pass through {@link SuspensionEnforcementFilter}.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain apiKeyFilterChain(
            HttpSecurity http,
            org.springframework.beans.factory.ObjectProvider<ApiKeyAuthenticationFilter> apiKeyFilterProvider,
            SuspensionEnforcementFilter suspensionFilter) throws Exception {
        var apiKeyFilter = apiKeyFilterProvider.getIfAvailable();
        http
                .securityMatcher(SecurityConfig::isApiKeyOrUnauthMcp)
                // Stateless Bearer/unauthenticated-MCP chain (never authenticates via cookies):
                // scope CSRF exemption to the exact chain matcher instead of csrf.disable().
                .csrf(csrf -> csrf.ignoringRequestMatchers(SecurityConfig::isApiKeyOrUnauthMcp))
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(h -> h
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(rp -> rp.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN)))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/ws", "/ws/**").denyAll()
                        .requestMatchers("/admin", "/admin/**").denyAll()
                        .requestMatchers("/api/profile/api-keys", "/api/profile/api-keys/**").denyAll()
                        .anyRequest().authenticated())
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> {
                            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            res.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
                            res.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
                            res.setHeader("WWW-Authenticate", "Bearer realm=\"intellistream-chat\"");
                            res.setHeader("Cache-Control", "no-store");
                            res.getWriter().write(
                                    "{\"code\":\"unauthorized\",\"message\":\"Authentication required. Provide Authorization: Bearer ichat_...\",\"error\":\"Authentication required\"}");
                        })
                        .accessDeniedHandler((req, res, ex) -> {
                            res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            res.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
                            res.setContentType(org.springframework.http.MediaType.APPLICATION_JSON_VALUE);
                            res.setHeader("Cache-Control", "no-store");
                            res.getWriter().write(
                                    "{\"code\":\"forbidden\",\"message\":\"API keys are not permitted on this endpoint.\",\"error\":\"API keys are not permitted on this endpoint.\"}");
                        }));
        if (apiKeyFilter != null) {
            // Register BEFORE AnonymousAuthenticationFilter (which runs BEFORE
            // ExceptionTranslationFilter), so an AccessDeniedException from AuthorizationFilter
            // sees an authenticated ApiKeyAuthenticationToken and triggers accessDeniedHandler (403)
            // rather than authenticationEntryPoint (401).
            http.addFilterBefore(apiKeyFilter, AnonymousAuthenticationFilter.class);
        }
        http.addFilterAfter(suspensionFilter, AuthorizationFilter.class);
        return http.build();
    }

    /**
     * API + MCP + WebSocket handshake for programmatic clients carrying a bearer JWT issued by Keycloak.
     * Personal API keys ({@code ichat_...}) are handled by {@link #apiKeyFilterChain} first.
     * Browser sessions (no {@code Authorization} header) fall through to {@link #webFilterChain}
     * and authenticate via the OIDC session cookie — {@code CurrentUser.resolve} accepts all three.
     */
    @Bean
    @Order(2)
    public SecurityFilterChain apiFilterChain(HttpSecurity http,
                                              SuspensionEnforcementFilter suspensionFilter) throws Exception {
        http
                .securityMatcher(SecurityConfig::isBearerApiOrWs)
                // Stateless Bearer-JWT chain (never authenticates via cookies): scope CSRF
                // exemption to the exact Bearer matcher instead of csrf.disable().
                .csrf(csrf -> csrf.ignoringRequestMatchers(SecurityConfig::isBearerApiOrWs))
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(h -> h
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(rp -> rp.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN)))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .oauth2ResourceServer(rs -> rs.jwt(jwt -> jwt.jwtAuthenticationConverter(new KeycloakRolesConverter())))
                // After AuthorizationFilter, i.e. last: the authentication is resolved by then, and
                // nothing reaches a handler without passing it. All chains get it — a suspended
                // account must be refused whether it arrives with an API key, bearer JWT, or a session
                // cookie, and the /ws handshake lands here too, so a client that reconnects after
                // being hung up on is turned away at the handshake rather than at CONNECT.
                .addFilterAfter(suspensionFilter, AuthorizationFilter.class);
        return http.build();
    }

    /**
     * Lazy bearer-JWT decoder for {@link #apiFilterChain}. Wraps discovery in a
     * {@link SupplierJwtDecoder} so startup does not require Keycloak to be reachable (matching
     * Spring Boot's default {@code issuer-uri} decoder), while adding an {@code azp}/{@code aud}
     * check on top of issuer and timestamp validation so a token issued to an unrelated client in
     * the same realm is refused.
     */
    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    @ConditionalOnProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri")
    public JwtDecoder jwtDecoder(
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuerUri,
            @Value("${ichat.security.jwt.accepted-clients:}") String acceptedClients,
            @Value("${spring.security.oauth2.client.registration.keycloak.client-id:}") String defaultClientId) {
        var clients = resolveAcceptedClients(acceptedClients, defaultClientId);
        return lazyJwtDecoder(issuerUri, clients);
    }

    /** Visible for testing. */
    static JwtDecoder lazyJwtDecoder(String issuerUri, Set<String> acceptedClients) {
        var validator = jwtValidator(issuerUri, acceptedClients);
        return new SupplierJwtDecoder(() -> {
            NimbusJwtDecoder decoder = JwtDecoders.fromIssuerLocation(issuerUri);
            decoder.setJwtValidator(validator);
            return decoder;
        });
    }

    /**
     * Parses comma-separated {@code ichat.security.jwt.accepted-clients}, falling back to this
     * app's own OIDC {@code client-id} when blank. Visible for testing.
     */
    static Set<String> resolveAcceptedClients(String acceptedClients, String defaultClientId) {
        var resolved = new LinkedHashSet<String>();
        if (acceptedClients != null && !acceptedClients.isBlank()) {
            for (var part : acceptedClients.split(",")) {
                var trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    resolved.add(trimmed);
                }
            }
        }
        if (resolved.isEmpty() && defaultClientId != null && !defaultClientId.isBlank()) {
            resolved.add(defaultClientId.trim());
        }
        if (resolved.isEmpty()) {
            throw new IllegalStateException(
                    "No accepted JWT client ids configured: set ichat.security.jwt.accepted-clients "
                            + "(or spring.security.oauth2.client.registration.keycloak.client-id)");
        }
        return Set.copyOf(resolved);
    }

    /**
     * Full bearer-JWT validator: Spring's default issuer + timestamp checks combined with the
     * accepted-client check on {@code azp}/{@code aud}. Visible for testing.
     */
    static OAuth2TokenValidator<Jwt> jwtValidator(String issuerUri, Set<String> acceptedClients) {
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuerUri),
                jwtClientValidator(acceptedClients));
    }

    /**
     * Accepts a token only when its {@code azp} equals, or its {@code aud} contains, one of the
     * configured client ids. Visible for testing.
     */
    static OAuth2TokenValidator<Jwt> jwtClientValidator(Set<String> acceptedClients) {
        var allowed = acceptedClients == null ? Set.<String>of() : Set.copyOf(acceptedClients);
        var error = new OAuth2Error(
                OAuth2ErrorCodes.INVALID_TOKEN,
                "Token azp/aud does not match any accepted client",
                null);
        return jwt -> {
            if (allowed.isEmpty()) {
                return OAuth2TokenValidatorResult.failure(error);
            }
            if (jwt.getClaim("azp") instanceof String azp && allowed.contains(azp)) {
                return OAuth2TokenValidatorResult.success();
            }
            var audiences = jwt.getAudience();
            if (audiences != null) {
                for (var aud : audiences) {
                    if (aud != null && allowed.contains(aud)) {
                        return OAuth2TokenValidatorResult.success();
                    }
                }
            }
            return OAuth2TokenValidatorResult.failure(error);
        };
    }

    /**
     * Browser pages: redirect to Keycloak login.
     */
    @Bean
    @Order(3)
    public SecurityFilterChain webFilterChain(
            HttpSecurity http,
            ClientRegistrationRepository clientRegistrationRepository,
            SuspensionEnforcementFilter suspensionFilter,
            org.springframework.beans.factory.ObjectProvider<ai.intellistream.chat.moderation.SuspendedSessionEvictor> sessionEvictor,
            org.springframework.beans.factory.ObjectProvider<ai.intellistream.chat.repository.UserRepository> userRepository,
            @Value("${spring.security.oauth2.client.provider.keycloak.issuer-uri}")
            String keycloakIssuerUri) throws Exception {
        // Fail here rather than at the first login attempt. A blank client secret is a valid
        // property value, so without this the app starts, reports healthy, and then nobody can
        // sign in — see OidcClientSecretCheck.
        OidcClientSecretCheck.verify(clientRegistrationRepository.findByRegistrationId("keycloak"));

        var csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName("_csrf");

        var registrationResolver = new RegistrationAuthorizationRequestResolver(clientRegistrationRepository);

        var requestCache = loginRequestCache();

        var csrfRepo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        // SameSite=Strict blocks cross-site submission even if the cookie leaks. We
        // intentionally don't call .secure(...) — without it the repository falls back
        // to request.isSecure() per request (see class-level comment).
        csrfRepo.setCookieCustomizer(c -> c.sameSite("Strict"));

        // Content-Security-Policy: ban inline script (pages must load chat.js / theme-loader.js
        // via <script src=…>); allow inline style because Thymeleaf templates use a few inline
        // style attributes; restrict connect-src to the same origin so WS/AJAX stays in-bounds.
        var csp = "default-src 'self'; "
                + "script-src 'self'; "
                // blob: is for one thing: the STOMP client's heartbeat runs in a Web Worker built
                // from a Blob (StompJS `heartbeatStrategy: 'worker'`). Page timers in a hidden tab
                // are throttled — Chrome to once a minute after five minutes — which starved the
                // 10s heartbeat, made the server hang up on every backgrounded tab and showed its
                // owner as offline; worker timers are not throttled. This does not widen what an
                // injected script could do: constructing a Blob already requires running script,
                // and worker-src is checked on its own, so script-src stays 'self' alone.
                + "worker-src 'self' blob:; "
                + "style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data: blob:; "
                + "font-src 'self' data:; "
                // Same-origin only. `'self'` covers the same-origin wss://…/ws STOMP endpoint;
                // the earlier `ws: wss:` scheme wildcards allowed outbound sockets to any host
                // (an exfil channel) and contradicted this comment.
                + "connect-src 'self'; "
                // YouTube and Vimeo embeds (rendered when a user posts a video URL).
                + "frame-src https://www.youtube.com https://www.youtube-nocookie.com https://player.vimeo.com; "
                // Block plugin embeds (<object>, <embed>, <applet>); without this they fall back to default-src 'self'.
                + "object-src 'none'; "
                + "frame-ancestors 'none'; "
                + "base-uri 'self'; "
                // form-action must include the Keycloak origin: Chromium enforces this
                // directive against the REDIRECT that follows a form submission, and the
                // logout POST 302s to Keycloak's end-session endpoint (RP-initiated
                // logout). With 'self' alone, Chrome aborts that redirect and sign-out
                // silently does nothing. Firefox doesn't check redirects, which is why
                // this went unnoticed.
                + "form-action 'self' " + originOf(keycloakIssuerUri);

        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/", "/css/**", "/js/**", "/img/**", "/fonts/**", "/webjars/**",
                                         "/actuator/health", "/branding/logo").permitAll()
                        // The session probe has to be reachable *after* the session dies, or it
                        // cannot report that it did — an authenticated route answers an expired
                        // session with a 302 to Keycloak, which a background fetch follows and
                        // resolves as a 200 full of login-page HTML. See SessionRestController.
                        // It discloses nothing: the caller's own sign-in state and their own name.
                        .requestMatchers(HttpMethod.GET, "/api/session").permitAll()
                        // /login is a redirect into the Keycloak round-trip (LoginRedirectConfig),
                        // reachable signed out or in, so it must not itself trigger the round-trip.
                        .requestMatchers(HttpMethod.GET, "/login").permitAll()
                        // Interactive Redoc API reference and OpenAPI 3.1 spec (public read-only
                        // documentation; can be switched off via ichat.api-docs.enabled=false).
                        .requestMatchers(HttpMethod.GET, "/api-docs", "/openapi.yaml").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api-docs", "/openapi.yaml").permitAll()
                        // One-time secrets: the page a link opens, and the two calls it makes. A
                        // secret may be meant for someone with no account, and a signed-in person
                        // arriving from an email carries no session cookie on that first navigation
                        // (SameSite=Strict), so neither can be behind the login redirect. The page
                        // looks nothing up; both calls answer 404 to anyone without the verifier
                        // derived from the link's key. See SecretShareRestController. The
                        // /s/{id}/sign-in route is deliberately NOT here: being refused is its job.
                        .requestMatchers(HttpMethod.GET, "/s/*").permitAll()
                        .requestMatchers(HttpMethod.POST, SECRET_KEY_HOLDER_ROUTES).permitAll()
                        // Admin console + branding mutations require the ichat-admin realm role
                        // (mapped to ROLE_ADMIN by KeycloakRolesConverter).
                        .requestMatchers("/admin", "/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepo)
                        .csrfTokenRequestHandler(csrfHandler)
                        // Only the two secret calls a link holder makes. They cannot carry a token:
                        // the page that makes them must not render one (it would rotate the
                        // SameSite=Strict CSRF cookie under every other open tab), and a visitor
                        // without an account has no session to tie one to. What CSRF would protect
                        // is already out of a forger's reach — each call does nothing without the
                        // verifier from the link's key, and a cross-site request carries no session.
                        .ignoringRequestMatchers(secretKeyHolderPosts()))
                .headers(h -> h
                        .contentSecurityPolicy(c -> c.policyDirectives(csp))
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(rp -> rp.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .httpStrictTransportSecurity(hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(31_536_000)))
                // Remember where the browser was going before it got bounced to Keycloak, so a
                // permalink survives the login round-trip. See loginRequestCache() for what is
                // deliberately NOT remembered.
                .requestCache(rc -> rc.requestCache(requestCache))
                .oauth2Login(login -> login
                        // Naming a login page is how Spring's generated one is switched OFF. With
                        // a single registration the entry point already went straight to Keycloak,
                        // but DefaultLoginPageGeneratingFilter still answered GET /login with a
                        // bare "Please sign in / Login with OAuth 2.0 / keycloak" page — and /login
                        // is exactly where Keycloak's "Back to Application" link after an email
                        // verification (or a password reset opened in another browser) lands, and
                        // what every Spring tutorial tells operators to put in the client's Home
                        // URL. LoginRedirectConfig turns the path into this same redirect, so the
                        // page is never seen; see the failureUrl note below before changing it.
                        .loginPage(LOGIN_URL)
                        // Must be explicit. The default is loginPage + "?error", which here would
                        // be the authorization endpoint itself: a failed token exchange (wrong
                        // client secret, clock skew) would bounce into Keycloak, whose SSO session
                        // answers silently, fail again, and loop without ever showing an error.
                        // The landing page is permitAll and says what happened.
                        .failureUrl("/?login=failed")
                        .authorizationEndpoint(ep -> ep.authorizationRequestResolver(registrationResolver))
                        .userInfoEndpoint(uie -> uie.userAuthoritiesMapper(keycloakAuthoritiesMapper()))
                        .successHandler(loginSuccessHandler(requestCache)))
                // Single sign-out: close any live WebSocket sessions for this user immediately so
                // background tabs / SharedWorkers cannot keep receiving private frames after logout,
                // then hit Keycloak's end-session endpoint and bounce back to the landing page.
                .logout(lo -> lo
                        .addLogoutHandler(websocketLogoutHandler(sessionEvictor, userRepository))
                        .logoutSuccessHandler(oidcLogoutSuccessHandler(clientRegistrationRepository)))
                // See the note on the API chain. The filter lets the login and logout endpoints
                // through, so a suspended user can still sign out of a session they can't use.
                .addFilterAfter(suspensionFilter, AuthorizationFilter.class);
        return http.build();
    }

    // ------------------------------------------------------------------ post-login landing ----
    //
    // The web chain used to end every login at {@code defaultSuccessUrl("/channels", true)}, and
    // the {@code true} is what made it unconditional: Spring's saved request was thrown away, so
    // opening a permalink while signed out put you on the welcome page and left you to find the
    // message yourself. The app ships a "Copy link to message" action and a {@code ?m=<id>} route
    // that renders context around an older message, which makes this a shipped feature defeating
    // another one — share a link with a colleague who isn't signed in and they land nowhere near
    // it. Slack and Mattermost both return you to the deep link.
    //
    // An unvalidated post-login redirect is an open-redirect vector, so none of this reads a URL
    // out of a request parameter. The target can only ever be a request that already reached this
    // application and was refused for want of authentication — Spring records it, we hand it back.

    /**
     * The saved-request store, with a matcher deciding what is worth coming back to.
     *
     * <p>Two of the exclusions are the security-relevant ones. Browser calls to {@code /api/**}
     * and the {@code /ws} handshake carry no {@code Authorization} header, so they do not match
     * {@link #isBearerApiOrWs} and fall through to <em>this</em> chain. Without the exclusion, a
     * background poll that happens to hit an expired session would save {@code /api/presence} as
     * the thing to resume — and the user's next interactive login would land on a page of JSON,
     * chosen by whichever XHR lost the race. Where a person ends up after signing in must be a
     * consequence of something they did, not of the app's own housekeeping.
     *
     * <p>The rest is ergonomics. Only GET, because a saved POST comes back as a redirect and a
     * redirect is a GET — the form would not be re-submitted, it would be silently dropped. And
     * only a request whose {@code Accept} asks for HTML, which is what separates a page the user
     * typed or clicked from the favicon fetch alongside it. {@code /favicon.ico} is not in the
     * permitAll list, so without that test it is authenticated like anything else, and the
     * classic version of this bug is landing on an icon after login.
     */
    public static RequestCache loginRequestCache() {
        var cache = new HttpSessionRequestCache();
        cache.setRequestMatcher(SecurityConfig::isResumableRequest);
        // Spring appends a bare `continue` parameter to the saved URL as a marker, so that
        // RequestCacheAwareFilter can recognise the replayed request later and hand the handler
        // back the original request's parameters and headers. That machinery exists for resuming
        // a POST; we only ever resume a GET, which the browser re-sends in full by itself, and
        // the success handler consumes the saved request outright. All the marker would do here
        // is leave "?m=1234&continue" in the address bar of every permalink anyone shares next.
        cache.setMatchingRequestParameterName(null);
        return cache;
    }

    /** @see #loginRequestCache() */
    static boolean isResumableRequest(HttpServletRequest request) {
        if (!"GET".equalsIgnoreCase(request.getMethod())) return false;
        var path = pathWithinApplication(request);
        if (path.startsWith("/api/") || path.equals("/api")) return false;
        if (path.equals("/ws") || path.startsWith("/ws/")) return false;
        // A missing Accept is allowed through: some minimal clients omit it entirely, and this
        // test is here to tell pages apart from sub-resources, not to police header hygiene.
        var accept = request.getHeader("Accept");
        return accept == null || accept.contains("text/html");
    }

    /**
     * Sends the browser to whatever it asked for before the login round-trip, or to
     * {@link #DEFAULT_LANDING_PAGE} when there was nothing worth resuming.
     */
    public static AuthenticationSuccessHandler loginSuccessHandler(RequestCache requestCache) {
        return new SavedRequestSuccessHandler(requestCache);
    }

    /** @see #loginSuccessHandler(RequestCache) */
    public static final class SavedRequestSuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

        private final RequestCache requestCache;

        public SavedRequestSuccessHandler(RequestCache requestCache) {
            this.requestCache = requestCache;
            setDefaultTargetUrl(DEFAULT_LANDING_PAGE);
            // Both of these are already the framework defaults. They are set anyway because they
            // are precisely the two switches that would turn this class into an open redirect —
            // one honours a target named in a query parameter, the other honours the Referer —
            // and a default nobody wrote down is not a decision, it is a thing that happens to
            // be true until someone changes it.
            setTargetUrlParameter(null);
            setUseReferer(false);
        }

        @Override
        public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                            Authentication authentication)
                throws IOException, ServletException {
            var saved = requestCache.getRequest(request, response);
            // Consumed either way: a saved request that survives its own login is a stale
            // destination waiting to hijack the next one.
            requestCache.removeRequest(request, response);
            var target = saved == null ? null : sameOriginTarget(saved.getRedirectUrl());
            if (target == null) {
                super.onAuthenticationSuccess(request, response, authentication);
                return;
            }
            clearAuthenticationAttributes(request);
            getRedirectStrategy().sendRedirect(request, response, target);
        }
    }

    /**
     * Reduce a saved request's absolute URL to its path and query, dropping the scheme, host and
     * port. Returns {@code null} when there is nothing safe to redirect to.
     *
     * <p>Visible for testing. A {@code SavedRequest} hands back an absolute URL that Spring built
     * from the server's own view of the request — including {@code Host} / {@code X-Forwarded-Host}.
     * Even with {@code RemoteIpValve} limiting forwarded headers to trusted proxies, keeping the
     * host would tie post-login landing to proxy configuration for no benefit — the destination is
     * on this origin by construction, so the redirect may as well be structurally incapable of
     * leaving it.
     *
     * <p>A path that is missing, relative, or starts with a second slash is refused rather than
     * repaired: {@code //evil.example/x} is a protocol-relative URL, and a browser reads it as
     * another origin even though it looks like a path. Note that it has to be caught on the way
     * in as well as on the way out — {@code URI} parses a leading {@code //} as an authority, so
     * {@code //evil.example/x} comes back with a perfectly innocent-looking path of {@code /x}.
     */
    public static String sameOriginTarget(String savedRedirectUrl) {
        if (savedRedirectUrl == null || savedRedirectUrl.startsWith("//")) return null;
        String path;
        String query;
        try {
            var uri = URI.create(savedRedirectUrl);
            path = uri.getRawPath();
            query = uri.getRawQuery();
        } catch (IllegalArgumentException notAUri) {
            return null;
        }
        if (path == null || path.isEmpty() || path.charAt(0) != '/') return null;
        if (path.length() > 1 && (path.charAt(1) == '/' || path.charAt(1) == '\\')) return null;
        return query == null ? path : path + "?" + query;
    }

    /**
     * Keep Boot from also mapping {@link SuspensionEnforcementFilter} onto the plain servlet chain.
     *
     * <p>It is a {@code Filter} bean, so servlet auto-registration would pick it up and run a copy
     * outside Spring Security, where the {@code SecurityContext} is empty and it can only skip.
     * Being a {@code OncePerRequestFilter}, that skip marks the request as already filtered and the
     * copy inside the security chain — the one with an authentication to inspect — never runs. The
     * enforcement would then be silently absent while all the wiring still looked right.
     */
    @Bean
    public FilterRegistrationBean<SuspensionEnforcementFilter> suspensionFilterServletRegistration(
            SuspensionEnforcementFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /** Same guard for {@link ApiKeyAuthenticationFilter}: run only inside {@link #apiKeyFilterChain}. */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnBean(ApiKeyAuthenticationFilter.class)
    public FilterRegistrationBean<ApiKeyAuthenticationFilter> apiKeyFilterServletRegistration(
            ApiKeyAuthenticationFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Apply {@code SameSite=Strict} to the JSESSIONID cookie. Spring Security's CSRF cookie
     * is configured separately in {@link #webFilterChain}; this supplier covers the session
     * cookie that the servlet container itself issues.
     */
    @Bean
    public CookieSameSiteSupplier sessionCookieSameSite() {
        return CookieSameSiteSupplier.ofStrict().whenHasName("JSESSIONID");
    }

    /** Scheme://host[:port] of a URI — the CSP source form of the Keycloak issuer. */
    private static String originOf(String uri) {
        var u = java.net.URI.create(uri);
        return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
    }

    private static LogoutSuccessHandler oidcLogoutSuccessHandler(ClientRegistrationRepository repo) {
        var handler = new OidcClientInitiatedLogoutSuccessHandler(repo);
        // Spring Security expands {baseUrl} to the live request scheme/host/port, so this
        // works whether you reach the app on localhost or the host's IP without further config.
        handler.setPostLogoutRedirectUri("{baseUrl}/");
        return handler;
    }

    /**
     * Mirrors {@link KeycloakRolesConverter} for the browser/oauth2Login path: extracts
     * {@code realm_access.roles} from the OIDC id-token claims and adds {@code ROLE_ADMIN}
     * iff the {@code ichat-admin} role is present. Without this, browser sessions would
     * never carry {@code ROLE_ADMIN} (only the JWT/resource-server chain ran the converter).
     */
    private static GrantedAuthoritiesMapper keycloakAuthoritiesMapper() {
        return authorities -> {
            Set<GrantedAuthority> mapped = new HashSet<>(authorities);
            for (var auth : authorities) {
                if (auth instanceof OidcUserAuthority oidc) {
                    Map<String, Object> realm = oidc.getIdToken().getClaimAsMap("realm_access");
                    if (realm != null && realm.get("roles") instanceof Collection<?> roles
                            && roles.contains(KeycloakRolesConverter.ADMIN_REALM_ROLE)) {
                        mapped.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
                    }
                }
            }
            return mapped;
        };
    }

    /** Request path with any deployment context path stripped, so the tests below are absolute. */
    private static String pathWithinApplication(HttpServletRequest request) {
        var path = request.getRequestURI();
        var ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        return path;
    }

    public static boolean isApiKeyOrUnauthMcp(HttpServletRequest request) {
        var path = pathWithinApplication(request);
        boolean isApi = path.startsWith("/api/") || path.equals("/api");
        boolean isMcp = path.equals("/mcp") || path.startsWith("/mcp/");
        boolean isWs = path.equals("/ws") || path.startsWith("/ws/");
        boolean isAdmin = path.equals("/admin") || path.startsWith("/admin/");
        var bearer = ApiKeyAuthenticationFilter.extractBearer(request);
        if (bearer != null && bearer.startsWith(ApiKeyService.TOKEN_PREFIX)) {
            return isApi || isMcp || isWs || isAdmin;
        }
        // Unauthenticated /mcp requests (or non-Bearer / blank Bearer headers on /mcp) land here so
        // MCP clients receive a clean 401 JSON + WWW-Authenticate header instead of a 302 login page.
        return isMcp && (bearer == null || bearer.isEmpty());
    }

    public static boolean isBearerApiOrWs(HttpServletRequest request) {
        var path = pathWithinApplication(request);
        // "/ws" exactly, not just "/ws/": the STOMP endpoint is registered at "/ws" with no
        // trailing slash, so a startsWith("/ws/") test never matched the handshake itself. A
        // bearer-authenticated client then fell through to the browser chain and was answered
        // with a 302 to the login page, which looks like a broken token rather than a routing
        // bug. Browsers never hit it because they authenticate with the session cookie.
        boolean isApi = path.startsWith("/api/") || path.equals("/api");
        boolean isMcp = path.equals("/mcp") || path.startsWith("/mcp/");
        boolean isWs = path.equals("/ws") || path.startsWith("/ws/");
        if (!(isApi || isMcp || isWs)) return false;
        var bearer = ApiKeyAuthenticationFilter.extractBearer(request);
        if (bearer == null || bearer.startsWith(ApiKeyService.TOKEN_PREFIX)) {
            return false;
        }
        // Blank "Authorization: Bearer " on /mcp is handled by apiKeyFilterChain (401 JSON);
        // on /api/** and /ws it stays on the JWT resource-server chain (401) rather than 302.
        return !isMcp || !bearer.isEmpty();
    }

    /**
     * Best-effort WebSocket teardown on HTTP logout so background tabs / SharedWorkers cannot keep
     * receiving private frames after sign-out. Exceptions are logged and swallowed so a transient
     * DB error never aborts sign-out or skips Keycloak's end-session redirect.
     */
    static org.springframework.security.web.authentication.logout.LogoutHandler websocketLogoutHandler(
            org.springframework.beans.factory.ObjectProvider<ai.intellistream.chat.moderation.SuspendedSessionEvictor> sessionEvictor,
            org.springframework.beans.factory.ObjectProvider<ai.intellistream.chat.repository.UserRepository> userRepository) {
        var log = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);
        return (req, res, auth) -> {
            try {
                var evictor = sessionEvictor == null ? null : sessionEvictor.getIfAvailable();
                var users = userRepository == null ? null : userRepository.getIfAvailable();
                var subject = ai.intellistream.chat.security.CurrentUser.subjectOf(auth);
                if (evictor != null && users != null && subject != null) {
                    users.findBySubject(subject).ifPresent(u -> evictor.closeAllFor(
                            u.getId(),
                            org.springframework.web.socket.CloseStatus.NORMAL.withReason("Logged out")));
                }
            } catch (RuntimeException e) {
                log.warn("Could not close WebSocket sessions during logout; proceeding with sign-out", e);
            }
        };
    }
}
