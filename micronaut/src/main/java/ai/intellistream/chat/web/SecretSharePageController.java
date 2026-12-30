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

import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.secretshare.SecretCodec;
import ai.intellistream.chat.secretshare.SecretShareProperties;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.service.AppSettingsService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Produces;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.views.ModelAndView;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Controller
@ExecuteOn(TaskExecutors.BLOCKING)
public class SecretSharePageController {

    private final CurrentUser currentUser;
    private final TimeFormats timeFormats;
    private final AppSettingsService settings;
    private final SecretShareProperties props;

    public SecretSharePageController(CurrentUser currentUser,
                                     TimeFormats timeFormats,
                                     AppSettingsService settings,
                                     SecretShareProperties props) {
        this.currentUser = currentUser;
        this.timeFormats = timeFormats;
        this.settings = settings;
        this.props = props;
    }

    public record LifetimeOption(long seconds, String label, boolean selected) {}

    @Get("/secrets")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    @Produces(MediaType.TEXT_HTML)
    public HttpResponse<?> secrets(Authentication auth, HttpRequest<?> request) {
        var me = currentUser.resolve(auth);
        var model = new HashMap<String, Object>();
        model.put("me", me);
        timeFormats.into(model, me, request);
        model.put("allowPublicSecrets", settings.publicSecretsAllowed());
        model.put("lifetimes", lifetimeOptions());
        model.put("maxPlaintextBytes", props.getMaxPlaintextBytes());
        model.put("displayMinutes", Math.max(1, props.getDisplaySeconds() / 60));
        return HttpResponse.ok(new ModelAndView<>("secrets", model))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Get("/s/{publicId}")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @Produces(MediaType.TEXT_HTML)
    public HttpResponse<?> view(@PathVariable String publicId,
                                HttpRequest<?> request) {
        if (!SecretCodec.isPublicId(publicId)) {
            return HttpResponse.notFound();
        }
        var model = new HashMap<String, Object>();
        timeFormats.into(model, null, request);
        return HttpResponse.ok(new ModelAndView<>("secret-view", model))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Robots-Tag", "noindex, nofollow");
    }

    @Get("/s/{publicId}/sign-in")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public HttpResponse<?> signIn(@PathVariable String publicId) {
        if (!SecretCodec.isPublicId(publicId)) {
            return HttpResponse.notFound();
        }
        return HttpResponse.seeOther(URI.create("/s/" + publicId));
    }

    List<LifetimeOption> lifetimeOptions() {
        return props.getLifetimes().stream()
                .map(d -> new LifetimeOption(d.toSeconds(), label(d), d.equals(props.getDefaultLifetime())))
                .toList();
    }

    static String label(Duration d) {
        if (d.toDays() > 0 && d.equals(Duration.ofDays(d.toDays()))) {
            return d.toDays() == 1 ? "1 day" : d.toDays() + " days";
        }
        if (d.toHours() > 0 && d.equals(Duration.ofHours(d.toHours()))) {
            return d.toHours() == 1 ? "1 hour" : d.toHours() + " hours";
        }
        long minutes = Math.max(1, d.toMinutes());
        return minutes == 1 ? "1 minute" : minutes + " minutes";
    }
}
