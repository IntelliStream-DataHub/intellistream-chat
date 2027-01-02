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

import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.NotificationPreferenceService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.ApiKeyDto;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.views.ModelAndView;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

@Controller("/profile")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class ProfileController {

    private static final URI PROFILE_URI = URI.create("/profile");

    private final CurrentUser currentUser;
    private final UserService userService;
    private final TimeFormats timeFormats;
    private final NotificationPreferenceService notificationPreferences;
    private final @Nullable ApiKeyService apiKeyService;
    private final boolean mcpEnabled;
    private final boolean apiDocsEnabled;

    public ProfileController(CurrentUser currentUser,
                             UserService userService,
                             TimeFormats timeFormats,
                             NotificationPreferenceService notificationPreferences,
                             @Nullable ApiKeyService apiKeyService,
                             @Value("${ichat.mcp.enabled:true}") boolean mcpEnabled,
                             @Value("${ichat.api-docs.enabled:true}") boolean apiDocsEnabled) {
        this.currentUser = currentUser;
        this.userService = userService;
        this.timeFormats = timeFormats;
        this.notificationPreferences = notificationPreferences;
        this.apiKeyService = apiKeyService;
        this.mcpEnabled = mcpEnabled;
        this.apiDocsEnabled = apiDocsEnabled;
    }

    @Get
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> profile(Authentication auth,
                                                     TenantContext tenant,
                                                     HttpRequest<?> request) {
        var me = currentUser.resolve(auth, tenant);
        var model = new HashMap<String, Object>();
        model.put("me", me);
        model.put("themes", UserService.ALLOWED_THEMES);
        model.put("zones", ZoneId.getAvailableZoneIds().stream().sorted().toList());
        var view = timeFormats.into(model, me, request);
        model.put("effectiveZone", view.zoneId());
        model.put("zoneSource", view.sourceToken());
        model.put("zoneIsChosen", me.zoneId() != null);
        model.put("hourCycles", HourCycle.values());
        model.put("dateStyles", DateStyle.values());
        model.put("sampleNow", Instant.now());
        model.put("emailNotifyDefault", notificationPreferences.accountEmailDefault(me));
        if (apiKeyService != null) {
            var now = Instant.now();
            model.put("apiKeysEnabled", apiKeyService.isEnabled());
            model.put("mcpEnabled", mcpEnabled);
            model.put("apiDocsEnabled", apiDocsEnabled);
            model.put("apiKeys", apiKeyService.listForUser(me.tenantId(), me.id()).stream()
                    .map(k -> ApiKeyDto.from(k, now))
                    .toList());
        }
        return new ModelAndView<>("profile", model);
    }

    @Post("/theme")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> updateTheme(@Nullable String theme, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        userService.updateTheme(me, theme);
        return HttpResponse.seeOther(PROFILE_URI);
    }

    @Post("/timezone")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> updateTimezone(@Nullable String zone, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        userService.chooseZone(me, zone);
        return HttpResponse.seeOther(PROFILE_URI);
    }

    @Post("/time-format")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> updateTimeFormat(@Nullable String hourCycle,
                                            @Nullable String dateStyle,
                                            Authentication auth,
                                            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        userService.updateTimeFormat(me, HourCycle.parse(hourCycle), DateStyle.parse(dateStyle));
        return HttpResponse.seeOther(PROFILE_URI);
    }

    @Post("/timezone/detected")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> detectedTimezone(@Nullable String zone, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        userService.recordDetectedZone(me, zone);
        return HttpResponse.noContent();
    }

    @Post("/timezone/prompt/dismiss")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> dismissZonePrompt(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        userService.dismissZonePrompt(me);
        return HttpResponse.noContent();
    }

    @Post("/tutorial/dismiss")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> dismissTutorial(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        userService.dismissTutorial(me);
        return HttpResponse.noContent();
    }
}
