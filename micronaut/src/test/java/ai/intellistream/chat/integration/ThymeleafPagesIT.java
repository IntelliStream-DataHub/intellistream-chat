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

import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.moderation.AuditService;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.SavedMessageService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end integration test rendering EVERY Thymeleaf HTML page, verifying OGNL Java record
 * resolution, auto-injected {@code _csrf} hidden form inputs, {@code sec:authorize="hasRole('ADMIN')"},
 * PRG flash messages, multipart CSRF on {@code POST /admin/logo}, {@code ?action=register} rewrite,
 * and Micronaut's native JSON-over-WebSocket JS bundle cutover against real PostgreSQL 18.
 */
@Testcontainers
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ThymeleafPagesIT implements TestPropertyProvider {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:19-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static final Path TEMP_ROOT = createTempRoot();

    private static Path createTempRoot() {
        try {
            Path dir = Files.createTempDirectory("ichat-mn-ui-it-");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
                } catch (Exception ignored) {}
            }));
            return dir;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Map<String, String> getProperties() {
        if (!POSTGRES.isRunning()) POSTGRES.start();
        return Map.ofEntries(
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret"),
                Map.entry("ichat.attachments.dir", TEMP_ROOT.resolve("attachments").toString()),
                Map.entry("ichat.avatars.dir", TEMP_ROOT.resolve("avatars").toString()),
                Map.entry("ichat.branding.dir", TEMP_ROOT.resolve("branding").toString()),
                Map.entry("ichat.search.lucene-dir", TEMP_ROOT.resolve("lucene").toString()),
                Map.entry("ichat.link-previews.dir", TEMP_ROOT.resolve("link-previews").toString()),
                Map.entry("ichat.write-behind.enabled", "false"),
                Map.entry("ichat.ratelimit.enabled", "false"),
                Map.entry("micronaut.http.client.follow-redirects", "false")
        );
    }

    @Inject @Client("/") HttpClient client;
    @Inject EmbeddedServer server;
    @Inject UserService userService;
    @Inject ChannelService channelService;
    @Inject ConversationService conversationService;
    @Inject MessageService messageService;
    @Inject ReactionService reactionService;
    @Inject PollService pollService;
    @Inject SavedMessageService savedService;
    @Inject AuditService auditService;
    @Inject ApiKeyService apiKeyService;

    private record BrowserSession(String sessionCookie, String xsrfCookie, String xsrfToken) {
        String cookieHeader() {
            return xsrfCookie == null ? sessionCookie : sessionCookie + "; " + xsrfCookie;
        }
    }

    @Test
    void rendersAllThymeleafPagesEnforcesSecurityCsrfAndServesMicronautJsBundles() throws Exception {
        // 1. Anonymous landing page + ?login=failed + ?action=register Keycloak redirect
        var landing = client.toBlocking().exchange(HttpRequest.GET("/"), String.class);
        assertThat(landing.code()).isEqualTo(200);
        assertThat(landing.body())
                .contains("Sign in with Keycloak")
                .contains("action=register")
                .doesNotContain("Signing in didn't complete");

        var failedLanding = client.toBlocking().exchange(HttpRequest.GET("/?login=failed"), String.class);
        assertThat(failedLanding.code()).isEqualTo(200);
        assertThat(failedLanding.body()).contains("Signing in didn't complete");

        var regRedirect = rawNoRedirectGet("/oauth2/authorization/keycloak?action=register", null);
        assertThat(regRedirect.statusCode()).isBetween(300, 399);
        assertThat(regRedirect.headers().firstValue("Location").orElse(""))
                .contains("/protocol/openid-connect/registrations");

        // Unauthenticated browser HTML navigations redirect to Keycloak with Base64URL-encoded ORIGINAL_URI
        // (including valid URLs containing ',' and ';' which Netty STRICT cookie encoder would reject raw);
        // /api/** stays 401 even when Accept: text/html is sent!
        var unauthChannels = rawNoRedirectHtmlGet("/channels", null);
        assertThat(unauthChannels.statusCode()).isEqualTo(303);
        assertThat(unauthChannels.headers().firstValue("Location").orElse(""))
                .isEqualTo("/oauth2/authorization/keycloak");
        String encodedChannels = ai.intellistream.chat.security.SameOriginPriorToLoginPersistence.encodeTarget("/channels");
        assertThat(unauthChannels.headers().allValues("Set-Cookie"))
                .anyMatch(c -> c.startsWith("ORIGINAL_URI=" + encodedChannels));

        var unauthSecretSignIn = rawNoRedirectHtmlGet("/s/AbCdEfGhIjKlMnOpQrSt01/sign-in", null);
        assertThat(unauthSecretSignIn.statusCode()).isEqualTo(303);
        assertThat(unauthSecretSignIn.headers().firstValue("Location").orElse(""))
                .isEqualTo("/oauth2/authorization/keycloak");
        String encodedSecret = ai.intellistream.chat.security.SameOriginPriorToLoginPersistence.encodeTarget("/s/AbCdEfGhIjKlMnOpQrSt01/sign-in");
        assertThat(unauthSecretSignIn.headers().allValues("Set-Cookie"))
                .anyMatch(c -> c.startsWith("ORIGINAL_URI=" + encodedSecret));

        var unauthCommaSemicolon = rawNoRedirectHtmlGet("/search?q=deploy,rollback;v2", null);
        assertThat(unauthCommaSemicolon.statusCode()).isEqualTo(303);
        assertThat(unauthCommaSemicolon.headers().firstValue("Location").orElse(""))
                .isEqualTo("/oauth2/authorization/keycloak");
        String encodedSearch = ai.intellistream.chat.security.SameOriginPriorToLoginPersistence.encodeTarget("/search?q=deploy,rollback;v2");
        assertThat(unauthCommaSemicolon.headers().allValues("Set-Cookie"))
                .anyMatch(c -> c.startsWith("ORIGINAL_URI=" + encodedSearch));

        var unauthApi = rawNoRedirectHtmlGet("/api/me", null);
        assertThat(unauthApi.statusCode()).isEqualTo(401);
        assertThat(unauthApi.headers().allValues("Set-Cookie"))
                .noneMatch(c -> c.startsWith("ORIGINAL_URI="));

        // Protocol-relative //evil.example/channels must NEVER save ORIGINAL_URI or redirect off-origin
        var protoRel = rawNoRedirectHtmlGet("//evil.example/channels", null);
        assertThat(protoRel.headers().allValues("Set-Cookie"))
                .noneMatch(c -> c.startsWith("ORIGINAL_URI="));

        // 2. Seed domain data (users, public/private channels, messages, reaction, poll, pin, DM, saved, audit)
        long t = Tenant.DEFAULT_TENANT_ID;
        var alice = userService.upsert(t, new UserService.ClaimView(
                "sub-ui-alice", "uialice", "alice@example.com", true, "UI Alice", true));
        var bob = userService.upsert(t, new UserService.ClaimView(
                "sub-ui-bob", "uibob", "bob@example.com", true, "UI Bob", false));

        var pubChan = channelService.create("general-ui", "General UI room", ChannelType.PUBLIC, alice, true);
        channelService.join(pubChan, bob);
        var privChan = channelService.create("secret-ui", "Private UI room", ChannelType.PRIVATE, alice, true);

        var msg1 = messageService.post(pubChan, alice, "Hello searchable world!");
        reactionService.addReaction(msg1.id(), bob, "👍");
        var pollMsg = messageService.post(pubChan, alice, "Lunch poll?");
        pollService.create(pollMsg, "Lunch?", List.of("Pizza", "Sushi"));
        messageService.pin(msg1.id(), alice);
        savedService.saveChannelMessage(msg1.id(), bob);

        var dm = conversationService.directBetween(alice, bob);
        conversationService.post(dm, alice, "Hey Bob in DM!");
        auditService.recordOnUser(alice, "test.audit", bob, "seeded audit row");

        // Establish browser sessions for normal user Bob and admin Alice
        var bobSess = loginBrowser("sub-ui-bob", "uibob", false);
        var aliceSess = loginBrowser("sub-ui-alice", "uialice", true);

        // Signed-in GET / redirects to /channels
        var rootSignedIn = rawNoRedirectGet("/", bobSess.cookieHeader());
        assertThat(rootSignedIn.statusCode()).isEqualTo(303);
        assertThat(rootSignedIn.headers().firstValue("Location").orElse("")).isEqualTo("/channels");

        // 3. GET /channels — non-admin vs admin (sec:authorize + first-visit CSRF sync + hidden _csrf input)
        var bobChannels = client.toBlocking().exchange(
                HttpRequest.GET("/channels").header(HttpHeaders.COOKIE, bobSess.sessionCookie()), String.class);
        assertThat(bobChannels.code()).isEqualTo(200);
        String firstVisitXsrf = extractCookieValue(bobChannels.getHeaders().getAll(HttpHeaders.SET_COOKIE), "XSRF-TOKEN");
        assertThat(firstVisitXsrf).isNotBlank();
        assertThat(bobChannels.body())
                .contains("name=\"_csrf\" content=\"" + firstVisitXsrf + "\"")
                .contains("name=\"_csrf\" value=\"" + firstVisitXsrf + "\"")
                .contains("uibob")
                .doesNotContain("me-is-workspace-admin");
        bobSess = new BrowserSession(bobSess.sessionCookie(), "XSRF-TOKEN=" + firstVisitXsrf, firstVisitXsrf);

        var aliceChannels = client.toBlocking().exchange(
                HttpRequest.GET("/channels").header(HttpHeaders.COOKIE, aliceSess.sessionCookie()), String.class);
        assertThat(aliceChannels.code()).isEqualTo(200);
        String aliceXsrf = extractCookieValue(aliceChannels.getHeaders().getAll(HttpHeaders.SET_COOKIE), "XSRF-TOKEN");
        assertThat(aliceChannels.body()).contains("me-is-workspace-admin");
        aliceSess = new BrowserSession(aliceSess.sessionCookie(), "XSRF-TOKEN=" + aliceXsrf, aliceXsrf);

        // Blank XSRF-TOKEN= cookie must mint and emit a matching Set-Cookie: XSRF-TOKEN
        var blankXsrfRes = client.toBlocking().exchange(
                HttpRequest.GET("/channels").header(HttpHeaders.COOKIE, bobSess.sessionCookie() + "; XSRF-TOKEN="),
                String.class);
        String reMintedXsrf = extractCookieValue(blankXsrfRes.getHeaders().getAll(HttpHeaders.SET_COOKIE), "XSRF-TOKEN");
        assertThat(reMintedXsrf).isNotBlank();
        assertThat(blankXsrfRes.body()).contains("name=\"_csrf\" content=\"" + reMintedXsrf + "\"");

        // Malicious/tossed XSRF-TOKEN cookie with HTML breakout chars must be rejected & re-minted
        var tossedXsrfRes = rawNoRedirectHtmlGet("/channels",
                bobSess.sessionCookie() + "; XSRF-TOKEN=x\"><script>alert(1)</script>");
        assertThat(tossedXsrfRes.statusCode()).isEqualTo(200);
        assertThat(tossedXsrfRes.body()).doesNotContain("<script>alert(1)</script>");
        assertThat(tossedXsrfRes.headers().allValues("Set-Cookie"))
                .anyMatch(c -> c.startsWith("XSRF-TOKEN="));

        // BREACH defense: text/html responses must NEVER be gzip-compressed even with Accept-Encoding: gzip
        var gzipProbe = rawNoRedirectHtmlGetWithEncoding("/channels", bobSess.cookieHeader(), "gzip");
        assertThat(gzipProbe.statusCode()).isEqualTo(200);
        assertThat(gzipProbe.headers().firstValue("Content-Encoding")).isEmpty();

        // Personal API key cannot access /profile (would leak API-key inventory) or POST /profile/*
        String bobApiKey = apiKeyService.create(bob, "ui-leak-test", 7).rawToken();
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/profile").bearerAuth(bobApiKey), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(403));
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.POST("/profile/theme", "theme=dark")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED_TYPE)
                        .bearerAuth(bobApiKey), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(403));

        // 4. Verify Micronaut native JSON-WS JS bundle cutover!
        var m = Pattern.compile("src=\"(/js/chat\\.bundle\\.min\\.js\\?v=[0-9a-f]+)\"").matcher(bobChannels.body());
        assertThat(m.find()).as("chat.bundle.min.js URL in /channels HTML").isTrue();
        String chatBundleUrl = m.group(1);
        var chatBundleRes = client.toBlocking().exchange(HttpRequest.GET(chatBundleUrl), String.class);
        assertThat(chatBundleRes.code()).isEqualTo(200);
        assertThat(chatBundleRes.body())
                .contains("/js/ws-shared-worker.js")
                .doesNotContain("StompJs");
        var workerRes = client.toBlocking().exchange(HttpRequest.GET("/js/ws-shared-worker.js"), String.class);
        assertThat(workerRes.code()).isEqualTo(200);
        assertThat(workerRes.body()).contains("onconnect");

        // 5. GET /channels/{id} (messages, reaction, poll, pin, anchor ?m=) + private non-member screen
        var pubPage = client.toBlocking().exchange(
                HttpRequest.GET("/channels/" + pubChan.id() + "?m=" + msg1.id())
                        .header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(pubPage.code()).isEqualTo(200);
        assertThat(pubPage.body())
                .contains("general-ui")
                .contains("Hello searchable world!")
                .contains("Showing context for an older message")
                .contains("👍")
                .contains("poll-placeholder");

        // Non-member GET /channels/{privId} and /channels/{privId}/files return 404 without echoing channel name
        var privDeniedPage = rawNoRedirectHtmlGet("/channels/" + privChan.id(), bobSess.cookieHeader());
        assertThat(privDeniedPage.statusCode()).isEqualTo(404);
        assertThat(privDeniedPage.body()).doesNotContain(privChan.name());

        var privFilesDeniedPage = rawNoRedirectHtmlGet("/channels/" + privChan.id() + "/files", bobSess.cookieHeader());
        assertThat(privFilesDeniedPage.statusCode()).isEqualTo(404);
        assertThat(privFilesDeniedPage.body()).doesNotContain(privChan.name());

        // 6. GET /conversations/{id}
        var dmPage = client.toBlocking().exchange(
                HttpRequest.GET("/conversations/" + dm.id())
                        .header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(dmPage.code()).isEqualTo(200);
        assertThat(dmPage.body()).contains("uialice").contains("Hey Bob in DM!");

        // 7. GET /profile + form POSTs with _csrf
        var profilePage = client.toBlocking().exchange(
                HttpRequest.GET("/profile").header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(profilePage.code()).isEqualTo(200);
        assertThat(profilePage.body()).contains("Profile settings").contains("API keys");

        var themePost = rawNoRedirectPost("/profile/theme", bobSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED,
                "_csrf=" + urlEnc(bobSess.xsrfToken()) + "&theme=dark");
        assertThat(themePost.statusCode()).isEqualTo(303);
        assertThat(userService.requireById(bob.id()).theme()).isEqualTo("dark");

        var tzPost = rawNoRedirectPost("/profile/timezone", bobSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED,
                "_csrf=" + urlEnc(bobSess.xsrfToken()) + "&zone=Europe%2FOslo");
        assertThat(tzPost.statusCode()).isEqualTo(303);
        var updatedBob = userService.requireById(bob.id());
        assertThat(updatedBob.zoneId()).isEqualTo("Europe/Oslo");
        assertThat(updatedBob.zonePromptDismissed()).isTrue();

        var tfPost = rawNoRedirectPost("/profile/time-format", bobSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED,
                "_csrf=" + urlEnc(bobSess.xsrfToken()) + "&hourCycle=H24&dateStyle=ISO");
        assertThat(tfPost.statusCode()).isEqualTo(303);

        var tutPost = rawNoRedirectPost("/profile/tutorial/dismiss", bobSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED, "_csrf=" + urlEnc(bobSess.xsrfToken()));
        assertThat(tutPost.statusCode()).isEqualTo(204);
        assertThat(userService.requireById(bob.id()).tutorialDismissed()).isTrue();

        // 8. Brand-new unprovisioned admin hitting GET /admin as their VERY FIRST request succeeds
        // (regression guard: AdminController.index must NOT open a @ReadOnly tx before CurrentUser.resolve)
        var freshAdminSess = loginBrowser("sub-brand-new-admin-7", "freshadmin7", true);
        var freshAdminPage = client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, freshAdminSess.sessionCookie()), String.class);
        assertThat(freshAdminPage.code()).isEqualTo(200);
        assertThat(freshAdminPage.body()).contains("Admin console").contains("freshadmin7");

        // GET /admin (403 for Bob, 200 for Alice) + POST /admin/title PRG flash + multipart POST /admin/logo
        String bobCookie = bobSess.cookieHeader();
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, bobCookie), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(403));

        var adminPage = client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), String.class);
        assertThat(adminPage.code()).isEqualTo(200);
        assertThat(adminPage.body())
                .contains("Admin console")
                .contains("general-ui")
                .contains("uibob")
                .contains("test.audit");

        var titlePost = rawNoRedirectPost("/admin/title", aliceSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED,
                "_csrf=" + urlEnc(aliceSess.xsrfToken()) + "&title=Acme+Chat");
        assertThat(titlePost.statusCode()).isEqualTo(303);
        var adminAfterFlash = client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), String.class);
        assertThat(adminAfterFlash.body()).contains("Title updated.").contains("Acme Chat");
        // Flash attribute is drained after one render
        var adminSecondLoad = client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), String.class);
        assertThat(adminSecondLoad.body()).doesNotContain("Title updated.");

        // Multipart POST /admin/logo with _csrf form part (no X-XSRF-TOKEN header)
        String boundary = "----IchatTestBoundary7357";
        byte[] tinyPng = new byte[] {
                (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n',
                0, 0, 0, 13, 'I', 'H', 'D', 'R', 0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0, (byte) 0x90, 0x77, 0x53, (byte) 0xDE
        };
        var mpHead = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"_csrf\"\r\n\r\n"
                + aliceSess.xsrfToken() + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"logo\"; filename=\"logo.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        var mpTail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1);
        byte[] mpBody = new byte[mpHead.length + tinyPng.length + mpTail.length];
        System.arraycopy(mpHead, 0, mpBody, 0, mpHead.length);
        System.arraycopy(tinyPng, 0, mpBody, mpHead.length, tinyPng.length);
        System.arraycopy(mpTail, 0, mpBody, mpHead.length + tinyPng.length, mpTail.length);
        var logoPost = rawNoRedirectPostBytes("/admin/logo", aliceSess.cookieHeader(),
                "multipart/form-data; boundary=" + boundary, mpBody);
        assertThat(logoPost.statusCode()).isEqualTo(303);
        var brandingLogo = client.toBlocking().exchange(
                HttpRequest.GET("/branding/logo").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), byte[].class);
        assertThat(brandingLogo.code()).isEqualTo(200);
        assertThat(brandingLogo.body()).isEqualTo(tinyPng);
        var tenantBrandingLogo = client.toBlocking().exchange(
                HttpRequest.GET("/branding/logo/" + Tenant.DEFAULT_SLUG).header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), byte[].class);
        assertThat(tenantBrandingLogo.code()).isEqualTo(200);
        assertThat(tenantBrandingLogo.body()).isEqualTo(tinyPng);
        // Anonymous callers without a custom-domain Host cannot read a tenant's custom logo:
        // /branding/logo/{slug} returns 403 (private, no-store) and /branding/logo redirects to the default SVG.
        assertThatThrownBy(() -> client.toBlocking().exchange(
                HttpRequest.GET("/branding/logo/" + Tenant.DEFAULT_SLUG), byte[].class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> {
                    var resp = ((HttpClientResponseException) e).getResponse();
                    assertThat(resp.code()).isEqualTo(403);
                    assertThat(resp.header(HttpHeaders.CACHE_CONTROL)).isEqualTo("private, no-store");
                });
        var anonLogoAfterUpload = rawNoRedirectGet("/branding/logo", null);
        assertThat(anonLogoAfterUpload.statusCode()).isEqualTo(302);
        assertThat(anonLogoAfterUpload.headers().firstValue("Location")).contains("/img/logo.svg");

        // Spoofed HTML bytes with Content-Type: image/png must be rejected by Tika MIME sniffing
        byte[] fakeHtml = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        byte[] spoofBody = new byte[mpHead.length + fakeHtml.length + mpTail.length];
        System.arraycopy(mpHead, 0, spoofBody, 0, mpHead.length);
        System.arraycopy(fakeHtml, 0, spoofBody, mpHead.length, fakeHtml.length);
        System.arraycopy(mpTail, 0, spoofBody, mpHead.length + fakeHtml.length, mpTail.length);
        var spoofLogoPost = rawNoRedirectPostBytes("/admin/logo", aliceSess.cookieHeader(),
                "multipart/form-data; boundary=" + boundary, spoofBody);
        assertThat(spoofLogoPost.statusCode()).isEqualTo(303);
        var adminSpoofFlash = client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), String.class);
        assertThat(adminSpoofFlash.body()).contains("Unsupported file type");

        // Negative and 64-bit-overflowing quotaMb must flash an error rather than granting unlimited quota
        var negQuota = rawNoRedirectPost("/admin/users/" + bob.id() + "/quota", aliceSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED,
                "_csrf=" + urlEnc(aliceSess.xsrfToken()) + "&quotaMb=-5");
        assertThat(negQuota.statusCode()).isEqualTo(303);
        assertThat(client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), String.class).body())
                .contains("non-negative");

        var overflowQuota = rawNoRedirectPost("/admin/users/" + bob.id() + "/quota", aliceSess.cookieHeader(),
                MediaType.APPLICATION_FORM_URLENCODED,
                "_csrf=" + urlEnc(aliceSess.xsrfToken()) + "&quotaMb=9999999999999999");
        assertThat(overflowQuota.statusCode()).isEqualTo(303);
        assertThat(client.toBlocking().exchange(
                HttpRequest.GET("/admin").header(HttpHeaders.COOKIE, aliceSess.cookieHeader()), String.class).body())
                .contains("non-negative");

        // 9. GET /files, /channels/{id}/files, /saved, /search
        var filesPage = client.toBlocking().exchange(
                HttpRequest.GET("/files").header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(filesPage.code()).isEqualTo(200).satisfies(c -> assertThat(filesPage.body()).contains("Your files"));

        var chanFilesPage = client.toBlocking().exchange(
                HttpRequest.GET("/channels/" + pubChan.id() + "/files")
                        .header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(chanFilesPage.code()).isEqualTo(200);
        assertThat(chanFilesPage.body()).contains("general-ui").contains("channel-files-table");

        var savedPage = client.toBlocking().exchange(
                HttpRequest.GET("/saved").header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(savedPage.code()).isEqualTo(200);
        assertThat(savedPage.body()).contains("1 saved message");

        var searchPage = client.toBlocking().exchange(
                HttpRequest.GET("/search?q=searchable").header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(searchPage.code()).isEqualTo(200);
        assertThat(searchPage.body()).contains("searchable").contains("general-ui");

        // 10. GET /secrets, /s/{22-char-id} (no CSRF cookie, no-store, no-referrer, noindex), /s/{id}/sign-in
        var secretsPage = client.toBlocking().exchange(
                HttpRequest.GET("/secrets").header(HttpHeaders.COOKIE, bobSess.cookieHeader()), String.class);
        assertThat(secretsPage.code()).isEqualTo(200);
        assertThat(secretsPage.getHeaders().get(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        assertThat(secretsPage.body()).contains("Share a secret");

        String validId = "AbCdEfGhIjKlMnOpQrSt01";
        var secretView = client.toBlocking().exchange(HttpRequest.GET("/s/" + validId), String.class);
        assertThat(secretView.code()).isEqualTo(200);
        assertThat(secretView.getHeaders().get(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        assertThat(secretView.getHeaders().get("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(secretView.getHeaders().get("X-Robots-Tag")).isEqualTo("noindex, nofollow");
        assertThat(secretView.getHeaders().getAll(HttpHeaders.SET_COOKIE))
                .noneMatch(c -> c.startsWith("XSRF-TOKEN="));
        assertThat(secretView.body()).contains("A secret was shared with you").doesNotContain("name=\"_csrf\"");

        assertThatThrownBy(() -> client.toBlocking().exchange(HttpRequest.GET("/s/short"), String.class))
                .isInstanceOf(HttpClientResponseException.class)
                .satisfies(e -> assertThat(((HttpClientResponseException) e).getStatus().getCode()).isEqualTo(404));

        var secretSignIn = rawNoRedirectGet("/s/" + validId + "/sign-in", bobSess.cookieHeader());
        assertThat(secretSignIn.statusCode()).isEqualTo(303);
        assertThat(secretSignIn.headers().firstValue("Location").orElse("")).isEqualTo("/s/" + validId);
    }

    private BrowserSession loginBrowser(String sub, String username, boolean admin) {
        var res = client.toBlocking().exchange(
                HttpRequest.GET("/api/test-csrf/session-login?sub=" + sub + "&username=" + username + "&admin=" + admin),
                String.class);
        String sessionCookie = res.getHeaders().getAll(HttpHeaders.SET_COOKIE).stream()
                .filter(c -> c.startsWith("SESSION="))
                .map(c -> c.split(";", 2)[0])
                .findFirst().orElseThrow();
        return new BrowserSession(sessionCookie, null, null);
    }

    private static String extractCookieValue(List<String> setCookies, String name) {
        String prefix = name + "=";
        return setCookies.stream()
                .filter(c -> c.startsWith(prefix))
                .map(c -> c.substring(prefix.length()).split(";", 2)[0])
                .findFirst().orElse("");
    }

    private java.net.http.HttpResponse<String> rawNoRedirectGet(String path, String cookie) throws Exception {
        try (var http = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build()) {
            var b = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + server.getPort() + path)).GET();
            if (cookie != null) b.header("Cookie", cookie);
            return http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private java.net.http.HttpResponse<String> rawNoRedirectHtmlGet(String path, String cookie) throws Exception {
        return rawNoRedirectHtmlGetWithEncoding(path, cookie, null);
    }

    private java.net.http.HttpResponse<String> rawNoRedirectHtmlGetWithEncoding(
            String path, String cookie, String acceptEncoding) throws Exception {
        try (var http = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build()) {
            var b = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + server.getPort() + path))
                    .header("Accept", "text/html,application/xhtml+xml,*/*")
                    .GET();
            if (cookie != null) b.header("Cookie", cookie);
            if (acceptEncoding != null) b.header("Accept-Encoding", acceptEncoding);
            return http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private java.net.http.HttpResponse<String> rawNoRedirectPost(String path, String cookie,
                                                                 String contentType, String body) throws Exception {
        return rawNoRedirectPostBytes(path, cookie, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private java.net.http.HttpResponse<String> rawNoRedirectPostBytes(String path, String cookie,
                                                                      String contentType, byte[] body) throws Exception {
        try (var http = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build()) {
            var b = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + server.getPort() + path))
                    .header("Content-Type", contentType)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body));
            if (cookie != null) b.header("Cookie", cookie);
            return http.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String urlEnc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
