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

import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import io.micronaut.security.token.Claims;
import io.micronaut.security.token.jwt.validator.GenericJwtClaimsValidator;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Enforces that every Bearer JWT carries an allowed client id in {@code azp} or {@code aud},
 * preventing tokens minted by the same Keycloak realm for an unrelated client from accessing
 * this API.
 */
@Singleton
public class BearerJwtClientValidator implements GenericJwtClaimsValidator<HttpRequest<?>> {

    private final Set<String> acceptedClients;

    public BearerJwtClientValidator(String acceptedClientsCsv) {
        this(acceptedClientsCsv, null);
    }

    @Inject
    public BearerJwtClientValidator(
            @Value("${ichat.security.jwt.accepted-clients:}") @Nullable String acceptedClientsCsv,
            @Value("${ichat.security.keycloak.client-id:ichat-client}") @Nullable String defaultClientId) {
        String effective = (acceptedClientsCsv != null && !acceptedClientsCsv.isBlank())
                ? acceptedClientsCsv
                : defaultClientId;
        this.acceptedClients = effective == null ? Set.of() : Arrays.stream(effective.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        if (this.acceptedClients.isEmpty()) {
            throw new IllegalStateException("ichat.security.jwt.accepted-clients must list at least one client id");
        }
    }

    @Override
    public boolean validate(Claims claims, HttpRequest<?> request) {
        return claims != null && matchesAcceptedClient(claims);
    }

    private boolean matchesAcceptedClient(Claims claims) {
        Object azp = claims.get("azp");
        if (azp instanceof String s && acceptedClients.contains(s)) {
            return true;
        }
        Object aud = claims.get("aud");
        if (aud instanceof String s && acceptedClients.contains(s)) {
            return true;
        }
        if (aud instanceof Collection<?> audList) {
            for (Object entry : audList) {
                if (entry instanceof String s && acceptedClients.contains(s)) {
                    return true;
                }
            }
        }
        return false;
    }
}
