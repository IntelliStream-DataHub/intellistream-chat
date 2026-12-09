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

package ai.intellistream.chat.web;

import ai.intellistream.chat.domain.AppSettings;
import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.service.AssetService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.ChannelSidebarDto;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.SidebarView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.exceptions.TemplateProcessingException;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.templateresolver.StringTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Renders every page template under {@code templates/} (excluding {@code fragments/}) through the
 * real {@link SpringTemplateEngine} against a real {@link AssetService} — in both production
 * (bundled) and development (unbundled) modes — so Thymeleaf 3.1 strict-mode SpEL errors (such as
 * {@code @bean} inside {@code th:href} or {@code th:content}), broken fragment signatures, and
 * mistyped expressions fail the unit test build rather than throwing a 500 in production.
 */
class AssetFragmentsTemplateTest {

    private static final Set<String> UNRESTRICTED_TH_ATTRS = Set.of(
            "with", "each", "if", "unless", "switch", "case");

    private static final class EngineHolder implements AutoCloseable {
        final SpringTemplateEngine engine;
        final GenericApplicationContext ctx;
        final Set<String> rendered = new HashSet<>();

        EngineHolder(boolean unbundled) {
            var resolver = new ClassLoaderTemplateResolver();
            resolver.setPrefix("templates/");
            resolver.setSuffix(".html");
            resolver.setTemplateMode(TemplateMode.HTML);
            resolver.setCharacterEncoding("UTF-8");
            resolver.setCacheable(false);

            this.ctx = new GenericApplicationContext();
            this.ctx.getBeanFactory().registerSingleton("assetService", new AssetService(unbundled));
            this.ctx.refresh();

            this.engine = new SpringTemplateEngine();
            this.engine.setTemplateResolver(resolver);
        }

        String render(String templateName, Map<String, Object> model) {
            var servletContext = new MockServletContext();
            var request = new MockHttpServletRequest(servletContext);
            var response = new MockHttpServletResponse();
            var exchange = JakartaServletWebApplication.buildApplication(servletContext)
                    .buildExchange(request, response);

            var vars = new HashMap<String, Object>(model);
            vars.put(ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                    new ThymeleafEvaluationContext(ctx, null));
            vars.putIfAbsent("appTitle", "IntelliStream Chat");
            vars.putIfAbsent("appLogoUrl", "/img/logo.svg");
            vars.putIfAbsent("appHasCustomLogo", false);
            vars.putIfAbsent("appFaviconUrl", "/img/favicon.svg?v=1");
            vars.putIfAbsent("fmt", new TimeFormats("UTC").forUser(null, Locale.ENGLISH));
            vars.putIfAbsent("askForZone", false);
            var out = engine.process(templateName, new WebContext(exchange, Locale.ENGLISH, vars));
            rendered.add(templateName);
            return out;
        }

        @Override
        public void close() {
            ctx.close();
        }
    }

    private static User viewer(String theme) {
        var u = new User("kc-alice", "alice", "alice@example.com", "Alice A");
        ReflectionTestUtils.setField(u, "id", 1L);
        u.setTheme(theme);
        return u;
    }

    private static Channel sampleChannel(User creator) {
        var ch = new Channel("general", "General", "Team chat", ChannelType.PUBLIC, creator);
        ReflectionTestUtils.setField(ch, "id", 10L);
        return ch;
    }

    private static SidebarView sampleSidebar() {
        var ch = new ChannelSidebarDto(10L, "general", "General", ChannelType.PUBLIC,
                true, false, 0L, 0L, NotificationLevel.DEFAULT);
        return new SidebarView(List.of(ch), List.of(), NotificationLevel.ALL, NotificationLevel.ALL);
    }

    private static ConversationDto sampleConversation() {
        return new ConversationDto(20L, ConversationType.DIRECT, "Bob B",
                "bob", "Bob B", false, 0L, 0L, NotificationLevel.DEFAULT);
    }

    private static MessageDto sampleChannelMessage() {
        return new MessageDto(100L, 10L, null, "alice", "Alice A", false, 0L,
                "hello", "<p>hello</p>", Instant.parse("2026-03-04T10:15:30Z"), null,
                List.of(), List.of(), 0L, List.of(), null, List.of(), null, null, null);
    }

    private static ConversationMessageDto sampleDmMessage() {
        return new ConversationMessageDto(200L, 20L, null, "bob", "Bob B", false, 0L,
                "hi there", "<p>hi there</p>", Instant.parse("2026-03-04T10:15:30Z"), null,
                0L, List.of(), List.of(), List.of(), null);
    }

    @ParameterizedTest(name = "unbundled={0}")
    @ValueSource(booleans = {false, true})
    void everyPageTemplateOnDiskRendersCleanlyInBothAssetModes(boolean unbundled) throws Exception {
        try (var holder = new EngineHolder(unbundled)) {
            var meDark = viewer("midnight");
            var meLight = viewer("default");
            var channel = sampleChannel(meDark);
            var sidebar = sampleSidebar();
            var conv = sampleConversation();
            String expectedEmojiPrefix = unbundled
                    ? "name=\"emoji-data-url\" content=\"/js/emoji-data.js\""
                    : "name=\"emoji-data-url\" content=\"/js/emoji-data.bundle.min.js?v=";

            // 1. channels.html (empty state AND active channel with message + calls available)
            var channelsEmpty = holder.render("channels", Map.ofEntries(
                    Map.entry("me", meLight),
                    Map.entry("sidebar", sidebar),
                    Map.entry("conversations", List.of(conv)),
                    Map.entry("messages", List.of()),
                    Map.entry("isMember", false),
                    Map.entry("isAdmin", false),
                    Map.entry("callsAvailable", false)));
            assertThat(channelsEmpty)
                    .contains("/css/vendor/highlight-github.min.css?v=11.12.0")
                    .contains(expectedEmojiPrefix);

            var emailNotifySample = new ai.intellistream.chat.web.dto.EmailNotifyDto(
                    null, null, null, true, 15, 120, 15, 120, false);
            var channelsActive = holder.render("channels", Map.ofEntries(
                    Map.entry("me", meDark),
                    Map.entry("sidebar", sidebar),
                    Map.entry("conversations", List.of(conv)),
                    Map.entry("activeChannelId", 10L),
                    Map.entry("activeChannel", channel),
                    Map.entry("messages", List.of(sampleChannelMessage())),
                    Map.entry("isMember", true),
                    Map.entry("isAdmin", true),
                    Map.entry("memberCount", 2L),
                    Map.entry("pinCount", 0L),
                    Map.entry("notifyLevel", NotificationLevel.DEFAULT),
                    Map.entry("notifyDefault", NotificationLevel.ALL),
                    Map.entry("emailNotify", emailNotifySample),
                    Map.entry("accountEmailDefault", emailNotifySample),
                    Map.entry("centeredOnAnchor", false),
                    Map.entry("callsAvailable", true)));
            assertThat(channelsActive)
                    .contains("/css/vendor/highlight-github-dark.min.css?v=11.12.0")
                    .contains(expectedEmojiPrefix)
                    .contains("#General")
                    .contains("channel-email-notify-form");

            // 2. conversation.html
            var convHtml = holder.render("conversation", Map.ofEntries(
                    Map.entry("me", meDark),
                    Map.entry("sidebar", sidebar),
                    Map.entry("conversations", List.of(conv)),
                    Map.entry("activeConversationId", 20L),
                    Map.entry("activeConversation", conv),
                    Map.entry("conversationNotifyLevel", NotificationLevel.DEFAULT),
                    Map.entry("messages", List.of(sampleDmMessage())),
                    Map.entry("conversationIsSolo", false),
                    Map.entry("memberCount", 2),
                    Map.entry("isAdmin", false),
                    Map.entry("callsAvailable", true)));
            assertThat(convHtml)
                    .contains("/css/vendor/highlight-github-dark.min.css?v=11.12.0")
                    .contains(expectedEmojiPrefix)
                    .contains("Bob B");

            // 3. saved.html
            var savedHtml = holder.render("saved", Map.of(
                    "me", meDark,
                    "savedCount", 3L));
            assertThat(savedHtml)
                    .contains("/css/vendor/highlight-github-dark.min.css?v=11.12.0")
                    .contains("<h1>Saved</h1>");

            // 4. admin.html
            var settings = AppSettings.copyOf(new AppSettings());
            var adminHtml = holder.render("admin", Map.of(
                    "me", meLight,
                    "settings", settings,
                    "channelRows", List.of(),
                    "userRows", List.of(),
                    "channelCreation", settings.getChannelCreation().name(),
                    "totalStorageBytes", 0L,
                    "defaultQuotaBytes", 2_147_483_648L,
                    "auditRows", List.of()));
            assertThat(adminHtml).contains("Admin · IntelliStream Chat");

            // 5. profile.html
            var apiKeySample = new ai.intellistream.chat.web.dto.ApiKeyDto(
                    1L, "Claude agent", "ichat_123456",
                    Instant.parse("2026-03-01T10:00:00Z"),
                    Instant.parse("2026-03-08T10:00:00Z"),
                    null, null, "ACTIVE");
            var profileHtml = holder.render("profile", Map.ofEntries(
                    Map.entry("me", meLight),
                    Map.entry("themes", UserService.ALLOWED_THEMES),
                    Map.entry("zones", List.of("UTC", "Europe/Oslo")),
                    Map.entry("effectiveZone", "UTC"),
                    Map.entry("zoneSource", "default"),
                    Map.entry("zoneIsChosen", false),
                    Map.entry("hourCycles", HourCycle.values()),
                    Map.entry("dateStyles", DateStyle.values()),
                    Map.entry("emailNotifyDefault", emailNotifySample),
                    Map.entry("apiKeysEnabled", true),
                    Map.entry("mcpEnabled", true),
                    Map.entry("apiDocsEnabled", true),
                    Map.entry("apiKeys", List.of(apiKeySample)),
                    Map.entry("sampleNow", Instant.parse("2026-03-04T10:15:30Z"))));
            assertThat(profileHtml)
                    .contains("Profile · IntelliStream Chat")
                    .contains("email-notify-default-form")
                    .contains("api-key-create-form")
                    .contains("Claude agent")
                    .contains("/api-docs");

            var profileNoDocsHtml = holder.render("profile", Map.ofEntries(
                    Map.entry("me", meLight),
                    Map.entry("themes", UserService.ALLOWED_THEMES),
                    Map.entry("zones", List.of("UTC")),
                    Map.entry("effectiveZone", "UTC"),
                    Map.entry("zoneSource", "default"),
                    Map.entry("zoneIsChosen", false),
                    Map.entry("hourCycles", HourCycle.values()),
                    Map.entry("dateStyles", DateStyle.values()),
                    Map.entry("emailNotifyDefault", emailNotifySample),
                    Map.entry("apiKeysEnabled", true),
                    Map.entry("mcpEnabled", true),
                    Map.entry("apiDocsEnabled", false),
                    Map.entry("apiKeys", List.of(apiKeySample)),
                    Map.entry("sampleNow", Instant.parse("2026-03-04T10:15:30Z"))));
            assertThat(profileNoDocsHtml)
                    .doesNotContain("/api-docs")
                    .doesNotContain("/openapi.yaml");

            // 6. files.html
            var usage = new StorageQuotaService.Usage(1L, "alice", "Alice A", 1024L, null, 2_147_483_648L);
            var filesHtml = holder.render("files", Map.of("me", meLight, "usage", usage));
            assertThat(filesHtml).contains("<h1>Your files</h1>");

            // 7. channel-files.html
            var channelFilesHtml = holder.render("channel-files", Map.of(
                    "me", meLight,
                    "channel", channel,
                    "canRead", true));
            assertThat(channelFilesHtml).contains("#General");

            // 8. search.html
            var searchHtml = holder.render("search", Map.of(
                    "me", meLight,
                    "query", "",
                    "searchQuery", "",
                    "scope", "accessible",
                    "canSearchEverywhere", false,
                    "results", SearchService.ResultPage.empty(0, 20),
                    "hits", List.of()));
            assertThat(searchHtml).contains("Search · IntelliStream Chat");

            // 9. secrets.html
            var secretsHtml = holder.render("secrets", Map.of(
                    "me", meLight,
                    "allowPublicSecrets", true,
                    "lifetimes", List.of(new SecretSharePageController.LifetimeOption(3600L, "1 hour", true)),
                    "maxPlaintextBytes", 16384,
                    "displayMinutes", 5));
            assertThat(secretsHtml).contains("Share a secret");

            // 10. secret-view.html
            var secretViewHtml = holder.render("secret-view", Map.of());
            assertThat(secretViewHtml).contains("A secret was shared with you");

            // 11. landing.html
            var landingHtml = holder.render("landing", Map.of());
            assertThat(landingHtml).contains("Sign in with Keycloak");

            // 12. api-docs.html (Redoc interactive API reference — no inline <script>)
            var apiDocsHtml = holder.render("api-docs", Map.of());
            assertThat(apiDocsHtml)
                    .contains("id=\"redoc-container\"")
                    .contains("/js/vendor/redoc.standalone.js?v=2.5.4")
                    .contains(unbundled ? "/js/api-docs.js" : "/js/api-docs.bundle.min.js")
                    .contains(".to-logo-ring")
                    .contains(".to-logo-thread")
                    .contains(".to-logo-core")
                    .contains(".to-logo-bead");

            // Ensure every non-fragment template on disk (including any future subdirectories such
            // as templates/error/*.html) was ACTUALLY rendered above — not merely listed in a set.
            var templatesDir = Path.of("src/main/resources/templates");
            Set<String> onDisk;
            try (var stream = Files.walk(templatesDir)) {
                onDisk = stream
                        .filter(p -> p.toString().endsWith(".html"))
                        .map(p -> templatesDir.relativize(p).toString().replace('\\', '/'))
                        .filter(rel -> !rel.startsWith("fragments/"))
                        .map(rel -> rel.replaceFirst("\\.html$", ""))
                        .collect(Collectors.toSet());
            }
            assertThat(holder.rendered)
                    .as("Every non-fragment template under templates/ must be rendered by this test")
                    .containsAll(onDisk);
        }
    }

    @Test
    void inlineBeanLookupInRestrictedThHrefFailsUnderThymeleaf31() {
        // Reproduces the exact production failure on Thymeleaf 3.1.5: evaluating @assetService
        // directly inside th:href throws TemplateProcessingException. (If a future Thymeleaf
        // upgrade relaxes this restriction, re-verify before weakening the template guard below.)
        var stringResolver = new StringTemplateResolver();
        stringResolver.setTemplateMode(TemplateMode.HTML);
        stringResolver.setCacheable(false);
        try (var ctx = new GenericApplicationContext()) {
            ctx.getBeanFactory().registerSingleton("assetService", new AssetService(false));
            ctx.refresh();
            var engine = new SpringTemplateEngine();
            engine.setTemplateResolver(stringResolver);

            var servletContext = new MockServletContext();
            var exchange = JakartaServletWebApplication.buildApplication(servletContext)
                    .buildExchange(new MockHttpServletRequest(servletContext), new MockHttpServletResponse());
            var vars = new HashMap<String, Object>();
            vars.put(ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                    new ThymeleafEvaluationContext(ctx, null));
            vars.put("me", viewer("midnight"));

            assertThatThrownBy(() -> engine.process(
                    "<link xmlns:th=\"http://www.thymeleaf.org\" rel=\"stylesheet\" "
                            + "th:href=\"${@assetService.hljsThemeUrl(me.theme)}\"/>",
                    new WebContext(exchange, Locale.ENGLISH, vars)))
                    .hasRootCauseInstanceOf(TemplateProcessingException.class)
                    .rootCause()
                    .hasMessageContaining("forbidden in this context");
        }
    }

    @Test
    void noTemplateUsesSpringBeanLookupsOutsideUnrestrictedThymeleafAttributes() throws Exception {
        // Thymeleaf 3.1 restricts @bean references inside attribute processors (th:href, th:src,
        // th:content, th:data-*, th:attr, etc.). Only allow ${@bean} inside th:with / th:each /
        // th:if / th:unless / th:switch / th:case, and reject it everywhere else.
        var thAttrWithBean = Pattern.compile(
                "\\bth:([a-z0-9-]+)\\s*=\\s*([\"'])(?:(?!\\2).)*?\\$\\{(?:[^'\"{}]|'[^']*')*?@[A-Za-z]");
        var templatesDir = Path.of("src/main/resources/templates");
        try (var stream = Files.walk(templatesDir)) {
            for (var path : stream.filter(p -> p.toString().endsWith(".html")).toList()) {
                var content = Files.readString(path);
                var matcher = thAttrWithBean.matcher(content);
                while (matcher.find()) {
                    var attrName = matcher.group(1);
                    assertThat(UNRESTRICTED_TH_ATTRS)
                            .as("Template %s uses @bean inside restricted attribute th:%s — "
                                    + "resolve it via th:with / th:each in fragments/assets.html instead",
                                    templatesDir.relativize(path), attrName)
                            .contains(attrName);
                }
            }
        }
    }
}
