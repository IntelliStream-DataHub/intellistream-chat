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

import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.TenantContext;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import org.jspecify.annotations.Nullable;

import java.util.Collection;

@Controller("/api")
public class SessionProbeController {

    private final CurrentUser currentUser;

    public SessionProbeController(CurrentUser currentUser) {
        this.currentUser = currentUser;
    }

    /**
     * Reports the caller's sign-in state, active workspace, and <em>domain handle</em> (via
     * {@link CurrentUser}, never the raw OIDC principal name) so {@code session-watch.js} matches
     * handles and detects cross-tab workspace switches consistently.
     */
    @Get("/session")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<SessionInfo> session(@Nullable Authentication auth,
                                             @Nullable TenantContext tenant) {
        SessionInfo body;
        if (auth == null) {
            body = new SessionInfo(false, null, null, false, null, null, false);
        } else if (tenant == null) {
            body = new SessionInfo(true, null, null, false, null, null, false);
        } else {
            var user = currentUser.resolve(auth, tenant);
            body = new SessionInfo(true, user.username(), user.id(), true,
                    tenant.tenantId(), tenant.slug(), CurrentUser.isWorkspaceAdmin(auth, tenant));
        }
        return HttpResponse.ok(body).header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Get("/me")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<MeInfo> me(Authentication auth, TenantContext tenant) {
        var user = currentUser.resolve(auth, tenant);
        var body = new MeInfo(user.id(), user.username(), user.displayName(),
                CurrentUser.isWorkspaceAdmin(auth, tenant), auth.getRoles(),
                tenant.tenantId(), tenant.slug());
        return HttpResponse.ok(body).header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Serdeable
    public record SessionInfo(boolean authenticated,
                              @Nullable String username,
                              @Nullable Long userId,
                              boolean hasTenant,
                              @Nullable Long tenantId,
                              @Nullable String tenantSlug,
                              boolean admin) {}

    @Serdeable
    public record MeInfo(Long id,
                         String username,
                         @Nullable String displayName,
                         boolean workspaceAdmin,
                         Collection<String> roles,
                         Long tenantId,
                         String tenantSlug) {}
}
