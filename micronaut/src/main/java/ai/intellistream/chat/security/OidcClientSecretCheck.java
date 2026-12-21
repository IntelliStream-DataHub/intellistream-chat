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

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.runtime.event.annotation.EventListener;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

/**
 * Fail-fast startup guard (matching Spring's {@code OidcClientSecretCheck}): refuses to boot when
 * OIDC login is enabled and {@code KEYCLOAK_CLIENT_SECRET} is empty rather than starting up and
 * failing every interactive login at the token exchange.
 */
@Singleton
@Requires(property = "micronaut.security.oauth2.enabled", notEquals = "false")
public class OidcClientSecretCheck {

    private final @Nullable String clientSecret;

    public OidcClientSecretCheck(
            @Value("${micronaut.security.oauth2.clients.keycloak.client-secret:}") @Nullable String clientSecret) {
        this.clientSecret = clientSecret;
    }

    @EventListener
    public void verifyOnStartup(StartupEvent event) {
        verify();
    }

    public void verify() {
        if (clientSecret == null || clientSecret.isBlank()) {
            throw new IllegalStateException(
                    "KEYCLOAK_CLIENT_SECRET (micronaut.security.oauth2.clients.keycloak.client-secret) "
                            + "must be non-blank when OIDC login is enabled (or set ICHAT_OIDC_ENABLED=false)");
        }
    }
}
