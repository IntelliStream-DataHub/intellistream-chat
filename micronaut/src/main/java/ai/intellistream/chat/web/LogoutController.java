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

import ai.intellistream.chat.config.SecurityHeadersFilter;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.ApplicationEventPublisher;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.event.LogoutEvent;
import io.micronaut.security.handlers.LogoutHandler;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * CSRF-protected {@code POST /logout} matching Spring Security's RP-initiated Keycloak logout:
 * clears the local session via Micronaut's {@link LogoutHandler}s, publishes {@link LogoutEvent}
 * (tearing down open WebSockets via {@code WsLogoutEventListener}), and redirects to Keycloak's
 * end-session endpoint with {@code client_id} and {@code post_logout_redirect_uri}.
 */
@Controller
public class LogoutController {

    private final List<LogoutHandler<HttpRequest<?>, io.micronaut.http.MutableHttpResponse<?>>> logoutHandlers;
    private final ApplicationEventPublisher<LogoutEvent> logoutEventPublisher;
    private final String endSessionUrl;
    private final String clientId;
    private final boolean oidcEnabled;

    public LogoutController(
            List<LogoutHandler<HttpRequest<?>, io.micronaut.http.MutableHttpResponse<?>>> logoutHandlers,
            ApplicationEventPublisher<LogoutEvent> logoutEventPublisher,
            @Value("${ichat.security.keycloak.issuer-uri}") String issuerUri,
            @Value("${ichat.security.keycloak.client-id:ichat-client}") String clientId,
            @Value("${micronaut.security.oauth2.enabled:true}") boolean oidcEnabled) {
        this.logoutHandlers = logoutHandlers;
        this.logoutEventPublisher = logoutEventPublisher;
        this.endSessionUrl = issuerUri.replaceAll("/+$", "") + "/protocol/openid-connect/logout";
        this.clientId = clientId;
        this.oidcEnabled = oidcEnabled;
    }

    @Post(value = "/logout", consumes = MediaType.ALL)
    @Secured(SecurityRule.IS_ANONYMOUS)
    public HttpResponse<?> logout(HttpRequest<?> request, @Nullable Authentication auth) {
        if (auth != null) {
            logoutEventPublisher.publishEvent(new LogoutEvent(auth, null, null));
        }
        URI target = buildRedirectTarget(request, auth);
        io.micronaut.http.MutableHttpResponse<?> response = HttpResponse.seeOther(target);
        for (var handler : logoutHandlers) {
            var handled = handler.logout(request);
            if (handled != null) {
                for (var cookie : handled.getCookies().getAll()) {
                    response.cookie(cookie);
                }
            }
        }
        return response;
    }

    private URI buildRedirectTarget(HttpRequest<?> request, @Nullable Authentication auth) {
        if (!oidcEnabled || auth == null) {
            return URI.create("/");
        }
        String postLogoutUri = resolveBaseOrigin(request) + "/";
        StringBuilder sb = new StringBuilder(endSessionUrl)
                .append("?client_id=").append(urlEncode(clientId))
                .append("&post_logout_redirect_uri=").append(urlEncode(postLogoutUri));
        Object idToken = auth.getAttributes().get("openIdToken");
        if (idToken instanceof String tok && !tok.isBlank()) {
            sb.append("&id_token_hint=").append(urlEncode(tok));
        }
        return URI.create(sb.toString());
    }

    private static String resolveBaseOrigin(HttpRequest<?> request) {
        boolean https = SecurityHeadersFilter.isEffectivelyHttps(request);
        String host = null;
        if (SecurityHeadersFilter.isTrustedProxyAddress(request.getRemoteAddress())) {
            host = request.getHeaders().get("X-Forwarded-Host");
            if (host != null && host.contains(",")) {
                host = host.substring(0, host.indexOf(',')).trim();
            }
        }
        if (host == null || host.isBlank()) {
            host = request.getHeaders().get(HttpHeaders.HOST);
        }
        if (host == null || host.isBlank()) {
            host = "localhost:8080";
        }
        return (https ? "https://" : "http://") + host.trim();
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
