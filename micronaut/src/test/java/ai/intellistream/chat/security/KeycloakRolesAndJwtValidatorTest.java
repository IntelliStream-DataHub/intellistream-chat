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

import io.micronaut.security.token.Claims;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KeycloakRolesAndJwtValidatorTest {

    @Test
    void mapsOnlyIchatAdminToRoleAdminAndIgnoresBareKeycloakAdmin() {
        var finder = new KeycloakRolesFinder();

        assertThat(finder.resolveRoles(Map.of("realm_access", Map.of("roles", List.of("admin", "ichat-user")))))
                .containsExactly("ROLE_USER");
        assertThat(finder.resolveRoles(Map.of("realm_access", Map.of("roles", List.of("ichat-admin")))))
                .containsExactly("ROLE_USER", "ROLE_ADMIN");
        assertThat(new ApiKeyAuthentication(1L, "alice", "sub-alice").getRoles())
                .containsExactly("ROLE_USER");
    }

    @Test
    void jwtClientValidatorRequiresAcceptedAzpOrAud() {
        var validator = new BearerJwtClientValidator("ichat-client, cli-client");

        assertThat(validator.validate(claims("ichat-client", null), null)).isTrue();
        assertThat(validator.validate(claims("other", "cli-client"), null)).isTrue();
        assertThat(validator.validate(claims("other", List.of("a", "ichat-client")), null)).isTrue();
        assertThat(validator.validate(claims("unrelated-app", List.of("account")), null)).isFalse();
        assertThat(validator.validate(claims(null, null), null)).isFalse();
    }

    private static Claims claims(Object azp, Object aud) {
        Claims c = mock(Claims.class);
        when(c.get("azp")).thenReturn(azp);
        when(c.get("aud")).thenReturn(aud);
        return c;
    }
}
