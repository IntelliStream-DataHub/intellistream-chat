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
     * Reports the caller's sign-in state and <em>domain handle</em> (via {@link CurrentUser}, never
     * the raw OIDC principal name) so {@code session-watch.js} matches email-shaped and suffixed
     * handles consistently.
     */
    @Get("/session")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public SessionInfo session(@Nullable Authentication auth) {
        if (auth == null) {
            return new SessionInfo(false, null, false);
        }
        var user = currentUser.resolve(auth);
        return new SessionInfo(true, user.username(), CurrentUser.isWorkspaceAdmin(auth));
    }

    @Get("/me")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public MeInfo me(Authentication auth) {
        var user = currentUser.resolve(auth);
        return new MeInfo(user.id(), user.username(), user.displayName(),
                CurrentUser.isWorkspaceAdmin(auth), auth.getRoles());
    }

    @Serdeable
    public record SessionInfo(boolean authenticated, @Nullable String username, boolean admin) {}

    @Serdeable
    public record MeInfo(Long id, String username, @Nullable String displayName,
                         boolean workspaceAdmin, Collection<String> roles) {}
}
