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

package ai.intellistream.chat.integration;

import ai.intellistream.chat.config.StaticAssetCacheFilter;
import ai.intellistream.chat.service.AssetService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MicronautStartupIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:18-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static {
        POSTGRES.start();
    }

    @Override
    public Map<String, String> getProperties() {
        return Map.of(
                "datasources.default.url", POSTGRES.getJdbcUrl(),
                "datasources.default.username", POSTGRES.getUsername(),
                "datasources.default.password", POSTGRES.getPassword(),
                "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm",
                "micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret"
        );
    }

    @Inject
    @Client("/")
    HttpClient client;

    @Inject
    Flyway flyway;

    @Inject
    AssetService assetService;

    @Test
    void bootsAgainstPostgres18AppliesAllFlywayMigrationsAndEnforcesHardenedCspAndHsts() {
        var response = client.toBlocking().exchange(HttpRequest.GET("/actuator/health"), String.class);
        assertThat(response.code()).isEqualTo(HttpStatus.OK.getCode());
        assertThat(response.body()).contains("\"status\":\"UP\"");

        String csp = response.header("Content-Security-Policy");
        assertThat(csp).isEqualTo(
                "default-src 'self'; "
                        + "script-src 'self'; "
                        + "worker-src 'self' blob:; "
                        + "style-src 'self' 'unsafe-inline'; "
                        + "img-src 'self' data: blob:; "
                        + "font-src 'self' data:; "
                        + "connect-src 'self'; "
                        + "frame-src https://www.youtube.com https://www.youtube-nocookie.com https://player.vimeo.com; "
                        + "object-src 'none'; "
                        + "frame-ancestors 'none'; "
                        + "base-uri 'self'; "
                        + "form-action 'self' http://localhost:8081");
        assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.header("X-Frame-Options")).isEqualTo("DENY");
        assertThat(response.header("Referrer-Policy")).isEqualTo("strict-origin-when-cross-origin");
        assertThat(response.header("X-XSS-Protection")).isEqualTo("0");
        assertThat(response.getHeaders().getAll(HttpHeaders.CACHE_CONTROL))
                .containsExactly("no-cache, no-store, max-age=0, must-revalidate");
        assertThat(response.header("Strict-Transport-Security")).isNull();

        // Loopback reverse proxy forwarding X-Forwarded-Proto: https triggers HSTS.
        var proxied = client.toBlocking().exchange(
                HttpRequest.GET("/actuator/health").header("X-Forwarded-Proto", "https"), String.class);
        assertThat(proxied.header("Strict-Transport-Security"))
                .isEqualTo("max-age=31536000; includeSubDomains");

        var info = flyway.info();
        assertThat(info.applied()).hasSizeGreaterThanOrEqualTo(21);
        assertThat(info.applied()).allMatch(m -> !m.getState().isFailed());
        assertThat(info.pending()).isEmpty();
    }

    @Test
    void servesVersionedAndUnversionedStaticAssetsAndNeverCachesErrorsAsImmutable() {
        String versionedCss = assetService.url("app");
        assertThat(versionedCss).startsWith("/css/app.bundle.min.css?v=");

        var versionedResp = client.toBlocking().exchange(HttpRequest.GET(versionedCss), String.class);
        assertThat(versionedResp.code()).isEqualTo(HttpStatus.OK.getCode());
        assertThat(versionedResp.getHeaders().getAll(HttpHeaders.CACHE_CONTROL))
                .containsExactly(StaticAssetCacheFilter.VERSIONED);
        assertThat(versionedResp.header(HttpHeaders.PRAGMA)).isNull();
        assertThat(versionedResp.header(HttpHeaders.EXPIRES)).isNotEqualTo("0");
        assertThat(versionedResp.getHeaders().getAll(HttpHeaders.SET_COOKIE)).isEmpty();

        var unversionedPath = versionedCss.substring(0, versionedCss.indexOf('?'));
        var unversionedResp = client.toBlocking().exchange(HttpRequest.GET(unversionedPath), String.class);
        assertThat(unversionedResp.code()).isEqualTo(HttpStatus.OK.getCode());
        assertThat(unversionedResp.getHeaders().getAll(HttpHeaders.CACHE_CONTROL))
                .containsExactly(StaticAssetCacheFilter.UNVERSIONED);
        assertThat(unversionedResp.header(HttpHeaders.PRAGMA)).isNull();
        assertThat(unversionedResp.header(HttpHeaders.EXPIRES)).isNotEqualTo("0");

        assertThatThrownBy(() -> client.toBlocking()
                .exchange(HttpRequest.GET("/js/missing-during-deploy.js?v=deadbeef"), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(ex -> {
                    var resp = ((HttpClientResponseException) ex).getResponse();
                    assertThat(resp.code()).isEqualTo(HttpStatus.NOT_FOUND.getCode());
                    assertThat(resp.getHeaders().getAll(HttpHeaders.CACHE_CONTROL))
                            .noneMatch(v -> v.contains("immutable"));
                });
    }
}
