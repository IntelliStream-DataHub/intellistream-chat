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

package ai.intellistream.chat.i18n;

import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.User;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpRequest;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves viewer time zone and formatting conventions into a {@link TimeView}.
 */
@Singleton
public class TimeFormats {

    private final ZoneId defaultZone;

    public TimeFormats(@Value("${ichat.default-zone:}") String defaultZone) {
        this.defaultZone = User.zoneOrSystemDefault(defaultZone);
    }

    public ZoneId defaultZone() {
        return defaultZone;
    }

    public TimeView forUser(@Nullable User user, @Nullable Locale locale) {
        var safeLocale = sanitize(locale);
        return new TimeView(zoneFor(user, safeLocale), safeLocale, sourceFor(user, safeLocale),
                user == null ? HourCycle.AUTO : user.hourCycle(),
                user == null ? DateStyle.AUTO : user.dateStyle());
    }

    public TimeView into(Map<String, Object> model, @Nullable User user, @Nullable Locale locale) {
        var view = forUser(user, locale);
        model.put("fmt", view);
        model.put("askForZone", view.source().isUnknown() && user != null && !user.zonePromptDismissed());
        return view;
    }

    public TimeView into(Map<String, Object> model, @Nullable User user, @Nullable HttpRequest<?> request) {
        Locale locale = null;
        if (request != null) {
            try {
                locale = request.getLocale().orElse(null);
            } catch (IllegalArgumentException ignored) {
                // Malformed Accept-Language header falls back to default locale rather than 400.
            }
        }
        return into(model, user, locale);
    }

    public ZoneId zoneFor(@Nullable User user, @Nullable Locale locale) {
        if (user == null) {
            return LocaleZones.guess(sanitize(locale)).orElse(defaultZone);
        }
        return user.effectiveZone(LocaleZones.guess(sanitize(locale)).orElse(defaultZone));
    }

    public ZoneSource sourceFor(@Nullable User user, @Nullable Locale locale) {
        if (user != null) {
            if (isValidZone(user.zoneId())) return ZoneSource.CHOSEN;
            if (isValidZone(user.detectedZoneId())) return ZoneSource.DETECTED;
            if (isValidZone(user.oidcZoneId())) return ZoneSource.ACCOUNT;
        }
        return LocaleZones.guess(sanitize(locale)).isPresent() ? ZoneSource.LOCALE : ZoneSource.DEFAULT;
    }

    private static boolean isValidZone(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return false;
        try {
            ZoneId.of(raw.trim());
            return true;
        } catch (java.time.DateTimeException ignored) {
            return false;
        }
    }

    private static Locale sanitize(@Nullable Locale locale) {
        if (locale == null || locale.getLanguage() == null || locale.getLanguage().isBlank()) {
            return Locale.getDefault();
        }
        return locale;
    }
}
