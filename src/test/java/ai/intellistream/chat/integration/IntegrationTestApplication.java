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

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import static org.mockito.Mockito.mock;

/**
 * Boots a slim Spring context for integration tests: JPA + Flyway + services,
 * skipping security/oauth2/web layers so the tests don't need a live Keycloak.
 *
 * Each integration test class points {@code ichat.search.lucene-dir} at its own
 * unique sub-directory (see the {@code @DynamicPropertySource} blocks in each IT)
 * so concurrent contexts don't fight over the Lucene index lock.
 */
@SpringBootApplication(
        scanBasePackages = {
                "ai.intellistream.chat.service",
                "ai.intellistream.chat.repository",
                "ai.intellistream.chat.search",
                // Service-layer, like the three above. AttachmentService now requires
                // StorageQuotaService and MessageService's moderation paths require the audit
                // trail, so omitting this package fails every IT at context startup.
                //
                // The standing rule is "don't widen this scan", and it means don't add `web` or
                // `config`: those pull in the controllers and the security autoconfiguration this
                // class deliberately excludes so tests need no live Keycloak. Adding another
                // service package is the rule being followed, not bent.
                "ai.intellistream.chat.moderation",
                "ai.intellistream.chat.slash",
                // Link previews: LinkPreviewService, its properties and the URL/SSRF helpers.
                // Service-layer; the fetch pool never runs in an IT unless a test posts a URL and
                // the guard refuses anything a Testcontainers box could reach anyway.
                "ai.intellistream.chat.linkpreview",
                // One-time secrets: SecretShareService, its properties and sweeper. Service-layer.
                "ai.intellistream.chat.secretshare",
                // Unread channel email notifications: MailProperties, MailConfiguration, formatter & service.
                "ai.intellistream.chat.mail"
        },
        exclude = {
                SecurityAutoConfiguration.class,
                ServletWebSecurityAutoConfiguration.class,
                OAuth2ClientAutoConfiguration.class,
                OAuth2ClientWebSecurityAutoConfiguration.class,
                OAuth2ResourceServerAutoConfiguration.class,
                OAuth2ResourceServerWebSecurityAutoConfiguration.class
        }
)
@EntityScan("ai.intellistream.chat.domain")
@EnableJpaRepositories("ai.intellistream.chat.repository")
public class IntegrationTestApplication {

    /**
     * The web-layer auto-configs are excluded above (no STOMP / WebSocket beans), but
     * {@link ai.intellistream.chat.slash.ReminderScheduler} and the presence event listener still
     * need {@code SimpMessagingTemplate} for their broadcast call. A no-op mock keeps the
     * context wireable; tests that care about the broadcast contract verify it on the mocks
     * they construct manually (e.g. {@code new ChatWebSocketController(..., mock(...))}).
     */
    @Bean
    public SimpMessagingTemplate simpMessagingTemplate() {
        return mock(SimpMessagingTemplate.class);
    }

    /**
     * {@code MessageService} records per-stage write-path timings. The metrics package is
     * deliberately outside this context's component scan (the scan stays narrow on purpose), so
     * supply the collaborator directly against a throwaway registry — the tests assert on
     * behaviour, not on the timers.
     */
    /**
     * {@code ChannelService} takes a {@code RateLimiter} for the channel-creation burst guard. The
     * {@code security} package is outside this context's scan, deliberately, so the bean is
     * supplied here rather than by widening it.
     *
     * <p>A real limiter, not a mock: it is in-memory and per-process, so it costs nothing, and a
     * mock returning false by default would fail every test that creates a channel while a mock
     * returning true would quietly disable the very guard an IT might be written to check.
     */
    @Bean
    public ai.intellistream.chat.security.RateLimiter rateLimiter() {
        return new ai.intellistream.chat.security.RateLimiter();
    }

    @Bean
    public ai.intellistream.chat.metrics.WritePathMetrics writePathMetrics() {
        return new ai.intellistream.chat.metrics.WritePathMetrics(
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }
}
