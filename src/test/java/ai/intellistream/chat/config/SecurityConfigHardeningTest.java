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

package ai.intellistream.chat.config;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.oauth2.jwt.Jwt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins the Unit D security hardening invariants: bearer-JWT client allow-listing (azp/aud +
 * lazy discovery + Vault property precedence), native forwarded-header / RemoteIpValve settings,
 * and workflow hardening in {@code .github/workflows/}.
 */
class SecurityConfigHardeningTest {

    private static final String ISSUER = "https://auth.example.com/realms/ichat-realm";

    private static Jwt.Builder baseJwt() {
        var now = Instant.now();
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(ISSUER)
                .subject("sub-1")
                .issuedAt(now.minusSeconds(10))
                .expiresAt(now.plusSeconds(300));
    }

    // --------------------------------------------------------- D1: JWT client (azp/aud) ----

    @Test
    void jwtClientValidator_acceptsMatchingAzp() {
        var validator = SecurityConfig.jwtClientValidator(Set.of("ichat-client"));
        var jwt = baseJwt()
                .claim("azp", "ichat-client")
                .audience(List.of("account"))
                .build();

        assertThat(validator.validate(jwt).hasErrors()).isFalse();
    }

    @Test
    void jwtClientValidator_acceptsMatchingAud() {
        var validator = SecurityConfig.jwtClientValidator(Set.of("ichat-client"));
        var jwt = baseJwt()
                .claim("azp", "other-client")
                .audience(List.of("account", "ichat-client"))
                .build();

        assertThat(validator.validate(jwt).hasErrors()).isFalse();
    }

    @Test
    void jwtClientValidator_acceptsSingleStringAud() {
        var validator = SecurityConfig.jwtClientValidator(Set.of("ichat-client"));
        var jwt = baseJwt()
                .claim("aud", "ichat-client")
                .build();

        assertThat(validator.validate(jwt).hasErrors()).isFalse();
    }

    @Test
    void jwtClientValidator_rejectsWhenNeitherAzpNorAudMatches() {
        var validator = SecurityConfig.jwtClientValidator(Set.of("ichat-client"));
        var jwt = baseJwt()
                .claim("azp", "other-app")
                .audience(List.of("account", "other-app"))
                .build();

        var result = validator.validate(jwt);
        assertThat(result.hasErrors()).isTrue();
        assertThat(result.getErrors()).anyMatch(e -> "invalid_token".equals(e.getErrorCode()));
    }

    @Test
    void jwtClientValidator_rejectsWhenBothAzpAndAudAreMissing() {
        var validator = SecurityConfig.jwtClientValidator(Set.of("ichat-client"));
        var jwt = baseJwt().build();

        var result = validator.validate(jwt);
        assertThat(result.hasErrors()).isTrue();
        assertThat(result.getErrors()).anyMatch(e -> "invalid_token".equals(e.getErrorCode()));
    }

    @Test
    void jwtClientValidator_supportsSeveralConfiguredClients() {
        var validator = SecurityConfig.jwtClientValidator(Set.of("ichat-client", "cli-client"));

        assertThat(validator.validate(baseJwt().claim("azp", "ichat-client").build()).hasErrors()).isFalse();
        assertThat(validator.validate(baseJwt().claim("azp", "cli-client").build()).hasErrors()).isFalse();
        assertThat(validator.validate(baseJwt().audience(List.of("cli-client")).build()).hasErrors()).isFalse();
        assertThat(validator.validate(baseJwt().claim("azp", "untrusted-client")
                .audience(List.of("account")).build()).hasErrors()).isTrue();
    }

    @Test
    void jwtClientValidator_rejectsWhenAllowedSetIsEmpty() {
        var validator = SecurityConfig.jwtClientValidator(Set.of());
        var jwt = baseJwt().claim("azp", "ichat-client").build();

        assertThat(validator.validate(jwt).hasErrors()).isTrue();
    }

    @Test
    void jwtValidator_keepsIssuerAndTimestampChecksAlongsideClientCheck() {
        var validator = SecurityConfig.jwtValidator(ISSUER, Set.of("ichat-client"));

        var valid = baseJwt().claim("azp", "ichat-client").build();
        assertThat(validator.validate(valid).hasErrors()).isFalse();

        var wrongIssuer = baseJwt()
                .issuer("https://other.example.com/realms/ichat-realm")
                .claim("azp", "ichat-client")
                .build();
        assertThat(validator.validate(wrongIssuer).hasErrors()).isTrue();

        var expired = baseJwt()
                .issuedAt(Instant.now().minusSeconds(600))
                .expiresAt(Instant.now().minusSeconds(300))
                .claim("azp", "ichat-client")
                .build();
        assertThat(validator.validate(expired).hasErrors()).isTrue();

        var wrongClient = baseJwt().claim("azp", "other-client").build();
        assertThat(validator.validate(wrongClient).hasErrors()).isTrue();
    }

    @Test
    void resolveAcceptedClients_splitsCommaListAndFallsBackToDefaultClientId() {
        assertThat(SecurityConfig.resolveAcceptedClients("ichat-client, cli-client , bot ", "ichat-client"))
                .containsExactlyInAnyOrder("ichat-client", "cli-client", "bot");
        assertThat(SecurityConfig.resolveAcceptedClients("", "vault-client"))
                .containsExactly("vault-client");
        assertThat(SecurityConfig.resolveAcceptedClients("   ", "vault-client"))
                .containsExactly("vault-client");
        assertThatThrownBy(() -> SecurityConfig.resolveAcceptedClients("", ""))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void lazyJwtDecoder_doesNotContactIssuerAtStartup() {
        // Pointing at an unreachable local port must not fail when constructing the decoder bean;
        // OIDC discovery only runs on the first bearer-JWT decode.
        var decoder = SecurityConfig.lazyJwtDecoder(
                "http://127.0.0.1:1/realms/unreachable", Set.of("ichat-client"));
        assertThat(decoder).isNotNull();
    }

    @Test
    void applicationYml_jwtAcceptedClientsDefaultsToClientIdAndHonoursVaultOverride() throws Exception {
        var defaultEnv = loadApplicationYml();
        assertThat(defaultEnv.getProperty("ichat.security.jwt.accepted-clients"))
                .isEqualTo("ichat-client");

        // Vault overrides keycloak.client-id and keycloak.issuer-uri ahead of application.yml.
        var vaultEnv = loadApplicationYml();
        var vaultProps = VaultEnvironmentPostProcessor.mapToSpringPropertiesForTesting(Map.of(
                "keycloak.client-id", "vault-chat-client",
                "keycloak.issuer-uri", "https://vault-kc.example.com/realms/prod"
        ));
        vaultEnv.getPropertySources().addFirst(new MapPropertySource(
                VaultEnvironmentPostProcessor.SOURCE_NAME, vaultProps));

        assertThat(vaultEnv.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri"))
                .isEqualTo("https://vault-kc.example.com/realms/prod");
        assertThat(vaultEnv.getProperty("ichat.security.jwt.accepted-clients"))
                .isEqualTo("vault-chat-client");

        // Explicit env var allows a second client on purpose.
        var multiClientEnv = loadApplicationYml();
        multiClientEnv.getPropertySources().addFirst(new MapPropertySource("env", Map.of(
                "ICHAT_JWT_ACCEPTED_CLIENTS", "ichat-client,second-client"
        )));
        assertThat(SecurityConfig.resolveAcceptedClients(
                multiClientEnv.getProperty("ichat.security.jwt.accepted-clients"),
                multiClientEnv.getProperty("spring.security.oauth2.client.registration.keycloak.client-id")))
                .containsExactlyInAnyOrder("ichat-client", "second-client");
    }

    // ----------------------------------------- D3+D4: native forwarded headers / Tomcat ----

    @Test
    void applicationYml_configuresNativeForwardHeadersAndRemoteIpProperties() throws Exception {
        var env = loadApplicationYml();

        assertThat(env.getProperty("server.forward-headers-strategy")).isEqualTo("native");
        assertThat(env.getProperty("server.tomcat.remoteip.remote-ip-header")).isEqualTo("X-Forwarded-For");
        assertThat(env.getProperty("server.tomcat.remoteip.protocol-header")).isEqualTo("X-Forwarded-Proto");
        assertThat(env.getProperty("server.tomcat.remoteip.host-header")).isEqualTo("X-Forwarded-Host");
        assertThat(env.getProperty("server.tomcat.remoteip.port-header")).isEqualTo("X-Forwarded-Port");

        // Which peers are trusted is deliberately not set here: Spring Boot's default
        // (loopback and the private ranges) applies, and an operator overrides it through
        // SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES, which Boot binds without a placeholder.
        assertThat(env.getProperty("server.tomcat.remoteip.internal-proxies")).isNull();
    }

    @Test
    void frontendProxyExamplesStripRfc7239ForwardedHeader() throws Exception {
        var frontend = Path.of("frontend.md");
        Assumptions.assumeTrue(Files.exists(frontend), "frontend.md not present in working directory");
        var text = Files.readString(frontend);

        assertThat(text).contains("server.forward-headers-strategy=native");
        assertThat(text).doesNotContain("server.forward-headers-strategy=framework");
        assertThat(text).contains("proxy_set_header Forwarded         \"\";");
        assertThat(text).contains("proxy_set_header   Forwarded         \"\";");
        assertThat(text).contains("http-request del-header Forwarded");
    }

    // --------------------------------------------------------------- D6: workflows ----

    @Test
    void releaseWorkflow_doesNotInterpolateTagNameDirectlyInShellRun() throws Exception {
        var release = Path.of(".github/workflows/release.yml");
        Assumptions.assumeTrue(Files.exists(release), "release.yml not present in working directory");
        var lines = Files.readAllLines(release);

        for (var line : lines) {
            if (line.stripLeading().startsWith("run:")) {
                assertThat(line).doesNotContain("github.event.release.tag_name");
            }
        }
        var content = String.join("\n", lines);
        assertThat(content).contains("RELEASE_TAG: ${{ github.event.release.tag_name }}");
        assertThat(content).contains("./scripts/package-release.sh \"$RELEASE_TAG\"");
    }

    @Test
    void ciWorkflow_declaresTopLevelReadOnlyContentsPermission() throws Exception {
        var ci = Path.of(".github/workflows/ci.yml");
        Assumptions.assumeTrue(Files.exists(ci), "ci.yml not present in working directory");
        var content = Files.readString(ci);

        assertThat(content).contains("\npermissions:\n  contents: read\n");
    }

    private static StandardEnvironment loadApplicationYml() throws Exception {
        var loader = new YamlPropertySourceLoader();
        var sources = loader.load("application.yml", new ClassPathResource("application.yml"));
        var env = new StandardEnvironment();
        // Replace default system/env sources so host env vars cannot interfere with property tests.
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        for (var ps : sources) {
            env.getPropertySources().addLast(ps);
        }
        return env;
    }
}
