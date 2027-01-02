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

package ai.intellistream.chat.slash;

import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.i18n.LocaleZones;
import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.i18n.ZoneSource;
import ai.intellistream.chat.linkpreview.LinkPreviewFetcher;
import ai.intellistream.chat.linkpreview.LinkPreviewProperties;
import ai.intellistream.chat.linkpreview.LinkPreviewService;
import ai.intellistream.chat.linkpreview.LinkUrls;
import ai.intellistream.chat.linkpreview.OutboundUrlGuard;
import ai.intellistream.chat.linkpreview.VideoLinks;
import ai.intellistream.chat.paste.HtmlToMarkdownConverter;
import ai.intellistream.chat.repository.LinkPreviewRepository;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.transaction.SynchronousTransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Phase6aUnitTest {

    private static User userWithZones(String zoneId, String detectedZoneId, String oidcZoneId) {
        return new User(1L, Tenant.DEFAULT_TENANT_ID, "sub-1", "alice", "alice@example.com", true, "Alice",
                Instant.now(), "default", false,
                zoneId, oidcZoneId, detectedZoneId,
                HourCycle.AUTO, DateStyle.AUTO, false,
                NotificationLevel.MENTIONS, NotificationLevel.ALL,
                false, null, null, null, null, null, null, false, null, null, null);
    }

    @Test
    void localeZonesAndTimeFormatsResolvePrecedenceConsistently() {
        assertThat(LocaleZones.guess(Locale.forLanguageTag("nb-NO"))).contains(ZoneId.of("Europe/Oslo"));
        assertThat(LocaleZones.guess(Locale.forLanguageTag("en"))).isEmpty();
        var formats = new TimeFormats("UTC");

        // Null user -> LOCALE or DEFAULT
        var anonNo = formats.forUser(null, Locale.forLanguageTag("nb"));
        assertThat(anonNo.zoneId()).isEqualTo("Europe/Oslo");
        assertThat(anonNo.source()).isEqualTo(ZoneSource.LOCALE);

        // CHOSEN > DETECTED > ACCOUNT > LOCALE > DEFAULT
        var chosen = formats.forUser(userWithZones("Asia/Tokyo", "Europe/London", "America/New_York"), Locale.US);
        assertThat(chosen.zoneId()).isEqualTo("Asia/Tokyo");
        assertThat(chosen.source()).isEqualTo(ZoneSource.CHOSEN);

        // Browser DETECTED outranks IdP ACCOUNT
        var detected = formats.forUser(userWithZones(null, "Europe/London", "America/New_York"), Locale.US);
        assertThat(detected.zoneId()).isEqualTo("Europe/London");
        assertThat(detected.source()).isEqualTo(ZoneSource.DETECTED);

        var account = formats.forUser(userWithZones(null, null, "America/New_York"), Locale.US);
        assertThat(account.zoneId()).isEqualTo("America/New_York");
        assertThat(account.source()).isEqualTo(ZoneSource.ACCOUNT);

        // Invalid/retired zone strings fall through consistently in both zoneFor and sourceFor
        var badZones = formats.forUser(userWithZones("Invalid/Zone", "   ", "Bogus/Area"), Locale.forLanguageTag("en"));
        assertThat(badZones.zoneId()).isEqualTo("UTC");
        assertThat(badZones.source()).isEqualTo(ZoneSource.DEFAULT);
    }

    @Test
    void linkUrlsVideoLinksAndSsrfGuard() {
        assertThat(LinkUrls.firstPreviewable("Check `https://ignored.example` and (https://example.com/a_(b))."))
                .contains("https://example.com/a_(b)");
        assertThat(LinkUrls.firstPreviewable("Secret: https://chat.example/s/abcdefghijklmnopqrstuv#key"))
                .isEmpty();

        var yt = VideoLinks.of("https://youtu.be/dQw4w9WgXcQ");
        assertThat(yt).isNotNull();
        assertThat(yt.embedUrl()).isEqualTo("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ");
        assertThat(yt.isVertical()).isFalse();

        var shorts = VideoLinks.of("https://www.youtube.com/shorts/abcDEF12345");
        assertThat(shorts).isNotNull();
        assertThat(shorts.isVertical()).isTrue();

        var guard = new OutboundUrlGuard(false);
        assertThatThrownBy(() -> guard.check(URI.create("http://127.0.0.1/admin")))
                .isInstanceOf(OutboundUrlGuard.RefusedException.class);
        assertThatThrownBy(() -> guard.check(URI.create("http://169.254.169.254/latest/meta-data/")))
                .isInstanceOf(OutboundUrlGuard.RefusedException.class);
        assertThatThrownBy(() -> guard.check(URI.create("file:///etc/passwd")))
                .isInstanceOf(OutboundUrlGuard.RefusedException.class);
        assertThatThrownBy(() -> guard.check(URI.create("http://localhost./")))
                .isInstanceOf(OutboundUrlGuard.RefusedException.class);
        assertThatThrownBy(() -> guard.check(URI.create("http://service.internal./")))
                .isInstanceOf(OutboundUrlGuard.RefusedException.class);
    }

    @Test
    void linkPreviewFetcherParsesHeadOnlyAndEnforcesRedirectGuard() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/article", exchange -> {
            byte[] body = ("<html><head>"
                    + "<meta property=\"og:title\" content=\"Micronaut 5\"/>"
                    + "<meta property=\"og:description\" content=\"Fast startup\"/>"
                    + "<meta property=\"og:site_name\" content=\"IntelliStream\"/>"
                    + "</head><body>" + "x".repeat(64_000) + "</body></html>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/redir-bad", exchange -> {
            exchange.getResponseHeaders().add("Location", "file:///etc/passwd");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/plain", exchange -> {
            byte[] body = "not html".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try (var fetcher = new LinkPreviewFetcher(new OutboundUrlGuard(true), 4096, 4096, Duration.ofSeconds(3), "TestBot/1.0")) {
            int port = server.getAddress().getPort();
            var meta = fetcher.fetchPage("http://127.0.0.1:" + port + "/article");
            assertThat(meta).isPresent();
            assertThat(meta.get().title()).isEqualTo("Micronaut 5");
            assertThat(meta.get().description()).isEqualTo("Fast startup");
            assertThat(meta.get().siteName()).isEqualTo("IntelliStream");

            assertThatThrownBy(() -> fetcher.fetchPage("http://127.0.0.1:" + port + "/redir-bad"))
                    .isInstanceOf(OutboundUrlGuard.RefusedException.class);
            assertThatThrownBy(() -> fetcher.fetchPage("http://127.0.0.1:" + port + "/plain"))
                    .hasMessageContaining("not HTML");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void linkPreviewServiceHandlesQueueSaturationWithoutRecursiveUpdateOrPoisoning(@TempDir Path tempDir) throws Exception {
        var props = new LinkPreviewProperties();
        props.setDir(tempDir.toString());
        props.setThreads(1);
        props.setQueueCapacity(1);

        var repo = mock(LinkPreviewRepository.class);
        when(repo.findByTenantIdAndUrlHash(anyLong(), anyString())).thenReturn(Optional.empty());

        SynchronousTransactionManager<Connection> tx = mock(SynchronousTransactionManager.class);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(tx.executeWrite(any())).thenAnswer(inv -> null);

        var fetcher = mock(LinkPreviewFetcher.class);
        when(fetcher.fetchPage(anyString())).thenAnswer(inv -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return Optional.empty();
        });

        long t = Tenant.DEFAULT_TENANT_ID;
        var svc = new LinkPreviewService(props, repo, tx, fetcher);
        try {
            var f1 = svc.resolve(t, "https://example.org/1");
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            var f2 = svc.resolve(t, "https://example.org/2"); // fills the 1-slot queue
            // 3rd URL overflows queue: must NOT throw IllegalStateException("Recursive update")
            var f3 = svc.resolve(t, "https://example.org/3");
            assertThat(f3.get(2, TimeUnit.SECONDS)).isEmpty();
            release.countDown();
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
            // Retrying URL 3 after queue drains must not be poisoned in inFlight
            var f3Retry = svc.resolve(t, "https://example.org/3");
            assertThat(f3Retry.get(5, TimeUnit.SECONDS)).isEmpty();
            verify(fetcher).fetchPage("https://example.org/3");
        } finally {
            release.countDown();
            // Shutdown pool cleanly
            var stop = LinkPreviewService.class.getDeclaredMethod("stop");
            stop.setAccessible(true);
            stop.invoke(svc);
        }
    }

    @Test
    void pollCommandPipeParsingAndEscaping() {
        var parts = PollCommand.parsePipeSeparated("Lunch? | Pizza | Sushi \\| Ramen | Tacos");
        assertThat(parts).containsExactly("Lunch?", "Pizza", "Sushi | Ramen", "Tacos");

        var edited = PollCommand.parseEditedCommand("/poll Updated? | Yes | No");
        assertThat(edited).isNotNull();
        assertThat(edited.question()).isEqualTo("Updated?");
        assertThat(edited.options()).containsExactly("Yes", "No");
        assertThat(PollCommand.parseEditedCommand("/pollute the river")).isNull();
    }

    @Test
    void htmlToMarkdownConvertsRichPaste() {
        var converter = new HtmlToMarkdownConverter();
        var res = converter.convert("<h2>Notes</h2><p>Hello <strong>world</strong> and <em>team</em></p><ul><li>One</li><li>Two</li></ul>");
        assertThat(res.convertible()).isTrue();
        assertThat(res.markdown()).contains("## Notes").contains("**world**").contains("_team_").contains("- One");
    }
}
