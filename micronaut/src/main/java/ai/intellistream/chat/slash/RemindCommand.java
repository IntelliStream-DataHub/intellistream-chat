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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Reminder;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ReminderRepository;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Singleton
public class RemindCommand implements SlashCommand {

    private static final Pattern DURATION = Pattern.compile(
            "^in\\s+(\\d+)\\s*(s|sec|seconds?|m|min|minutes?|h|hr|hours?|d|days?)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern AT_TIME = Pattern.compile(
            "^at\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TARGET = Pattern.compile(
            "^(me|@[A-Za-z0-9_.-]{1,100})\\b");

    private final ChannelService channelService;
    private final UserService userService;
    private final ReminderRepository reminderRepo;
    private final Clock clock;
    private final ZoneId defaultZone;

    @Inject
    public RemindCommand(ChannelService channelService,
                         UserService userService,
                         ReminderRepository reminderRepo,
                         @Value("${ichat.default-zone:}") String defaultZone) {
        this(channelService, userService, reminderRepo, Clock.systemUTC(),
                User.zoneOrSystemDefault(defaultZone));
    }

    public RemindCommand(ChannelService channelService,
                         UserService userService,
                         ReminderRepository reminderRepo,
                         Clock clock,
                         ZoneId defaultZone) {
        this.channelService = channelService;
        this.userService = userService;
        this.reminderRepo = reminderRepo;
        this.clock = clock;
        this.defaultZone = defaultZone;
    }

    @Override public String name() { return "remind"; }

    @Override public String help() {
        return "/remind me|@username in 5m|at 14:00 to <message>";
    }

    @Override
    @Transactional
    public SlashCommandResult execute(Channel channel, User author, String args) {
        channelService.requireWriteAccess(channel, author);
        var parsed = parse(args, author);
        reminderRepo.save(Reminder.createNew(
                channel.tenantId(), channel.id(), author.id(),
                parsed.target() == null ? null : parsed.target().id(),
                parsed.fireAt(), parsed.body()));
        var zone = zoneFor(author);
        var when = describeWhen(parsed.fireAt(), zone, clock.instant());
        var delivery = parsed.target() == null
                ? "I'll send it to you as a direct message"
                : "@" + parsed.target().username() + " gets it as a direct message from you";
        return SlashCommandResult.privately("⏰ Reminder set for " + when + " (" + zone.getId()
                + "). " + delivery + ": “" + parsed.body() + "”");
    }

    private ZoneId zoneFor(@Nullable User user) {
        return user == null ? defaultZone : user.effectiveZone(defaultZone);
    }

    public Parsed parse(@Nullable String args, User caller) {
        if (args == null || args.isBlank()) {
            throw new IllegalArgumentException("Usage: " + help());
        }
        var input = args.trim();
        User target = caller;
        boolean targetSelf = true;
        var m = TARGET.matcher(input);
        if (m.find()) {
            var raw = m.group(1);
            input = input.substring(m.end()).stripLeading();
            if (!raw.equalsIgnoreCase("me")) {
                var username = raw.substring(1);
                target = userService.requireByUsername(caller.tenantId(), username);
                targetSelf = target.id().equals(caller.id());
            }
        }
        Instant fireAt;
        var dm = DURATION.matcher(input);
        var am = AT_TIME.matcher(input);
        if (dm.find()) {
            long amount;
            try {
                amount = Long.parseLong(dm.group(1));
            } catch (NumberFormatException overflow) {
                throw new IllegalArgumentException("That's too far in the future. " + help());
            }
            if (amount < 1) {
                throw new IllegalArgumentException("Pick a positive time. " + help());
            }
            var unit = dm.group(2).toLowerCase(Locale.ROOT);
            Duration d;
            try {
                d = toDuration(amount, unit);
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("That's too far in the future. " + help());
            }
            if (d.compareTo(Duration.ofDays(366)) > 0) {
                throw new IllegalArgumentException("Pick a time within about a year. " + help());
            }
            fireAt = clock.instant().plus(d);
            input = input.substring(dm.end()).stripLeading();
        } else if (am.find()) {
            fireAt = parseAt(am, clock.instant().atZone(zoneFor(caller)));
            input = input.substring(am.end()).stripLeading();
        } else {
            throw new IllegalArgumentException(
                    "Couldn't parse a time. Use \"in 5m\" / \"in 1h\" / \"at 14:00\". " + help());
        }
        if (input.regionMatches(true, 0, "to ", 0, 3)) input = input.substring(3).stripLeading();
        else if (input.regionMatches(true, 0, "that ", 0, 5)) input = input.substring(5).stripLeading();
        if (input.isEmpty()) throw new IllegalArgumentException("Reminder text is required. " + help());
        if (input.length() > 7500) {
            throw new IllegalArgumentException("Reminder text is too long (max 7500 chars).");
        }
        return new Parsed(targetSelf ? null : target, fireAt, input);
    }

    private static Duration toDuration(long amount, String unit) {
        return switch (unit) {
            case "s", "sec", "second", "seconds" -> Duration.ofSeconds(amount);
            case "m", "min", "minute", "minutes" -> Duration.ofMinutes(amount);
            case "h", "hr", "hour", "hours" -> Duration.ofHours(amount);
            case "d", "day", "days" -> Duration.ofDays(amount);
            default -> throw new IllegalArgumentException("Unknown unit: " + unit);
        };
    }

    private static Instant parseAt(Matcher m, ZonedDateTime now) {
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        var ampm = m.group(3);
        if (ampm != null) {
            if (hour < 1 || hour > 12) throw new IllegalArgumentException("Invalid hour for am/pm: " + hour);
            if (ampm.equalsIgnoreCase("pm") && hour != 12) hour += 12;
            else if (ampm.equalsIgnoreCase("am") && hour == 12) hour = 0;
        }
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            throw new IllegalArgumentException("Invalid time");
        }
        var target = now.with(LocalTime.of(hour, minute));
        if (!target.isAfter(now)) target = target.plusDays(1);
        return target.toInstant();
    }

    static String describeWhen(Instant when, ZoneId zone, Instant now) {
        var z = when.atZone(zone);
        var today = now.atZone(zone).toLocalDate();
        var on = z.toLocalDate().equals(today) ? "today"
                : z.toLocalDate().equals(today.plusDays(1)) ? "tomorrow"
                : z.toLocalDate().toString();
        return on + " at " + z.toLocalTime().withSecond(0).withNano(0);
    }

    public record Parsed(@Nullable User target, Instant fireAt, String body) {}
}
