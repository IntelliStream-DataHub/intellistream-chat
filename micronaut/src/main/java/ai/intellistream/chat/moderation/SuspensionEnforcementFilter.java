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

package ai.intellistream.chat.moderation;

import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.security.TenantContext;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ServerFilter;
import io.micronaut.http.filter.ServerFilterPhase;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Blocks suspended accounts at the HTTP boundary using {@link SuspensionRegistry}'s lock-free
 * per-tenant memory check immediately after {@code TenantResolutionFilter} attaches
 * {@link TenantContext}.
 *
 * <p>Always allows static assets, {@code /branding/}, {@code /actuator/health}, auth routes,
 * {@code /workspaces}, and {@code /no-workspace} so a user suspended in Tenant A can still sign
 * out or switch to Tenant B where they remain active.
 */
@ServerFilter("/**")
public final class SuspensionEnforcementFilter implements Ordered {

    private static final Logger log = LoggerFactory.getLogger(SuspensionEnforcementFilter.class);

    public static final String SUSPENDED_MESSAGE =
            "Your account has been suspended in this workspace. Contact an administrator if you think this is a mistake.";

    private static final String[] ALWAYS_ALLOWED_PREFIXES = {
            "/css/", "/js/", "/img/", "/fonts/", "/webjars/", "/branding/",
            "/oauth2/", "/login", "/logout", "/actuator/health", "/error"
    };

    private static final String[] ALWAYS_ALLOWED_EXACT_OR_SUBPATH = {
            "/workspaces", "/no-workspace"
    };

    public static final String JSON_BODY = """
            {"code":"account_suspended","message":"%s","error":"%s"}"""
            .formatted(SUSPENDED_MESSAGE, SUSPENDED_MESSAGE);

    private static final String HTML_BODY = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Account suspended</title>
            <style>
              body { font-family: system-ui, sans-serif; margin: 4rem auto; max-width: 32rem;
                     padding: 0 1.5rem; line-height: 1.6; }
              h1 { font-size: 1.5rem; margin-bottom: .5rem; }
              p { color: #444; }
              a { color: #2563eb; }
            </style></head>
            <body><h1>Account suspended</h1><p>%s</p>
            <p><a href="/workspaces">Switch workspace</a></p></body></html>
            """.formatted(SUSPENDED_MESSAGE);

    private final SuspensionRegistry registry;

    public SuspensionEnforcementFilter(SuspensionRegistry registry) {
        this.registry = registry;
    }

    @Override
    public int getOrder() {
        // Strictly after TenantResolutionFilter (SECURITY.after() - 5) so TenantContext is present.
        return ServerFilterPhase.SECURITY.after();
    }

    @RequestFilter
    public @Nullable HttpResponse<?> checkSuspended(HttpRequest<?> request) {
        if (!registry.anySuspended()) {
            return null;
        }
        String path = request.getPath();
        if (isAlwaysAllowed(path)) {
            return null;
        }
        var authOpt = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
        if (authOpt.isEmpty()) {
            return null;
        }
        var auth = authOpt.get();
        boolean blocked = false;
        if (auth instanceof ApiKeyAuthentication apiKeyAuth) {
            blocked = registry.isSuspendedUserId(apiKeyAuth.getUserId());
        } else {
            var tenantOpt = request.getAttribute(TenantContext.REQUEST_ATTR, TenantContext.class);
            if (tenantOpt.isPresent()) {
                Object sub = auth.getAttributes().get("sub");
                if (sub instanceof String s && registry.isSuspended(tenantOpt.get().tenantId(), s)) {
                    blocked = true;
                }
            } else {
                log.debug("SuspensionEnforcementFilter saw authenticated request to {} without TenantContext; "
                        + "relying on CurrentUser DB backstop", path);
            }
        }
        if (!blocked) {
            return null;
        }
        log.info("Refused request from suspended account {} to {}", auth.getName(), path);
        return denyResponse(path);
    }

    public static HttpResponse<String> denyResponse(String path) {
        if (isProgrammatic(path)) {
            return HttpResponse.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .body(JSON_BODY);
        }
        return HttpResponse.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.TEXT_HTML_TYPE)
                .body(HTML_BODY);
    }

    static boolean isAlwaysAllowed(@Nullable String path) {
        if (path == null) return false;
        for (String prefix : ALWAYS_ALLOWED_PREFIXES) {
            if (path.startsWith(prefix)) return true;
        }
        for (String root : ALWAYS_ALLOWED_EXACT_OR_SUBPATH) {
            if (path.equals(root) || path.startsWith(root + "/")) return true;
        }
        return false;
    }

    static boolean isProgrammatic(@Nullable String path) {
        if (path == null) return true;
        return path.equals("/api") || path.startsWith("/api/")
                || path.equals("/mcp") || path.startsWith("/mcp/")
                || path.equals("/ws") || path.startsWith("/ws/");
    }
}
