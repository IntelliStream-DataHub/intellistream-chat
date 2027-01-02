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

import com.nimbusds.jwt.JWT;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.token.RolesFinder;
import io.micronaut.security.token.config.TokenConfiguration;
import io.micronaut.security.token.jwt.validator.DefaultJwtAuthenticationFactory;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.Optional;

/**
 * Wraps fully validated JWT authentications in {@link BearerJwtAuthentication} with pre-parsed
 * Keycloak organization memberships so downstream filters can verify Bearer-JWT provenance strictly
 * via {@code instanceof}, only after every signature, expiration, and claims validator has succeeded.
 */
@Singleton
@Replaces(DefaultJwtAuthenticationFactory.class)
public class BearerJwtAuthenticationFactory extends DefaultJwtAuthenticationFactory {

    private final KeycloakOrgClaimsParser orgClaimsParser;

    public BearerJwtAuthenticationFactory(TokenConfiguration tokenConfiguration, RolesFinder rolesFinder) {
        this(tokenConfiguration, rolesFinder, new KeycloakOrgClaimsParser());
    }

    @Inject
    public BearerJwtAuthenticationFactory(TokenConfiguration tokenConfiguration,
                                          RolesFinder rolesFinder,
                                          KeycloakOrgClaimsParser orgClaimsParser) {
        super(tokenConfiguration, rolesFinder);
        this.orgClaimsParser = orgClaimsParser;
    }

    @Override
    public Optional<Authentication> createAuthentication(JWT token) {
        return super.createAuthentication(token)
                .map(auth -> new BearerJwtAuthentication(auth, orgClaimsParser.parse(auth.getAttributes())));
    }
}
