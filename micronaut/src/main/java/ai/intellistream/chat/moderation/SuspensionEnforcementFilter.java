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
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.RequestFilter;
import io.micronaut.http.annotation.ServerFilter;
import io.micronaut.http.filter.ServerFilterPhase;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.SecurityFilter;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * Blocks suspended accounts at the HTTP boundary using {@link SuspensionRegistry}'s lock-free
 * memory check immediately after Micronaut's {@link SecurityFilter} populates authentication.
 */
@ServerFilter("/**")
public final class SuspensionEnforcementFilter implements Ordered {

    private final SuspensionRegistry registry;

    public SuspensionEnforcementFilter(SuspensionRegistry registry) {
        this.registry = registry;
    }

    @Override
    public int getOrder() {
        return ServerFilterPhase.SECURITY.after();
    }

    @RequestFilter
    public @Nullable HttpResponse<?> checkSuspended(HttpRequest<?> request) {
        if (!registry.anySuspended()) {
            return null;
        }
        var authOpt = request.getAttribute(SecurityFilter.AUTHENTICATION, Authentication.class);
        if (authOpt.isEmpty()) {
            return null;
        }
        var auth = authOpt.get();
        if (auth instanceof ApiKeyAuthentication apiKeyAuth && registry.isSuspended(apiKeyAuth.getUserId())) {
            return HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Account suspended"));
        }
        Object sub = auth.getAttributes().get("sub");
        if (sub instanceof String s && registry.isSuspendedSubject(s)) {
            return HttpResponse.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Account suspended"));
        }
        return null;
    }
}
