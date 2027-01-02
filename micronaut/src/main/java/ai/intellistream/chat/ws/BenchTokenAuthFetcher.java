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

package ai.intellistream.chat.ws;

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.service.UserService;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.core.async.publisher.Publishers;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.runtime.event.annotation.EventListener;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.AuthenticationFetcher;
import jakarta.inject.Singleton;
import org.reactivestreams.Publisher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Load-benchmark only ({@code @Requires(env = "bench")} AND explicit {@code ichat.bench.token}
 * property — never active in production). Authenticates a single pre-shared benchmark Bearer token
 * in memory (mirroring locally cached JWKS JWT verification) against a real persisted benchmark
 * {@link ai.intellistream.chat.domain.User} row in the default tenant so 100k-connection Netty
 * benchmarks can run without a Keycloak instance while still exercising real {@link WsHub},
 * {@link WsInboundGate}, and PostgreSQL 18 channel authorization.
 */
@Singleton
@Requires(env = "bench")
@Requires(property = "ichat.bench.token")
public class BenchTokenAuthFetcher implements AuthenticationFetcher<HttpRequest<?>> {

    private final byte[] expectedTokenBytes;
    private final UserService userService;
    private volatile ApiKeyAuthentication cachedAuth;

    public BenchTokenAuthFetcher(@Value("${ichat.bench.token}") String token,
                                 UserService userService) {
        if (token == null || token.length() < 16) {
            throw new IllegalStateException("ichat.bench.token must be at least 16 characters");
        }
        this.expectedTokenBytes = token.getBytes(StandardCharsets.UTF_8);
        this.userService = userService;
    }

    @EventListener
    public void onStartup(StartupEvent event) {
        var user = userService.upsert(Tenant.DEFAULT_TENANT_ID, new UserService.ClaimView(
                "bench-sub-alice", "alice", "alice@bench.test", true, "Bench Alice", false));
        this.cachedAuth = new ApiKeyAuthentication(
                Tenant.DEFAULT_TENANT_ID, Tenant.DEFAULT_SLUG,
                user.id(), user.username(), user.subject());
    }

    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE + 5;
    }

    @Override
    public Publisher<Authentication> fetchAuthentication(HttpRequest<?> request) {
        ApiKeyAuthentication auth = cachedAuth;
        if (auth == null) {
            return Publishers.empty();
        }
        String header = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
        if (header == null || header.length() < 8 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Publishers.empty();
        }
        String presented = header.substring(7).trim();
        if (!MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), expectedTokenBytes)) {
            return Publishers.empty();
        }
        return Publishers.just(auth);
    }
}
