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
import ai.intellistream.chat.domain.User;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Singleton
public class SlashCommandService {

    public static final String ESCAPE_HINT =
            "To post a line that starts with a slash, escape it (\\/leave), wrap it in backticks, "
                    + "or type one space before it.";

    private static final int MAX_ECHOED_NAME = 32;

    private final Map<String, SlashCommand> byName;

    public SlashCommandService(List<SlashCommand> commands) {
        var map = new HashMap<String, SlashCommand>(commands.size());
        for (var c : commands) map.put(c.name().toLowerCase(Locale.ROOT), c);
        this.byName = Map.copyOf(map);
    }

    public static boolean looksLikeCommand(@Nullable String body) {
        if (body == null || body.length() < 2 || body.charAt(0) != '/') return false;
        return Character.isLetter(body.charAt(1));
    }

    public SlashCommandResult dispatch(Channel channel, User author, @Nullable String body) {
        if (!looksLikeCommand(body)) return SlashCommandResult.NOT_HANDLED;
        var trimmed = body.strip();
        int space = -1;
        for (int i = 1; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                space = i;
                break;
            }
        }
        var name = (space < 0 ? trimmed.substring(1) : trimmed.substring(1, space)).toLowerCase(Locale.ROOT);
        var args = space < 0 ? "" : trimmed.substring(space + 1).trim();
        var cmd = byName.get(name);
        if (cmd == null) return SlashCommandResult.rejected(unknownCommandNotice(name));
        var result = cmd.execute(channel, author, args);
        return result == null ? SlashCommandResult.silent() : result;
    }

    public String unknownCommandNotice(String name) {
        var shown = name.length() > MAX_ECHOED_NAME ? name.substring(0, MAX_ECHOED_NAME) + "…" : name;
        return "/" + shown + " isn't a command here, so nothing was sent. "
                + "Type /help for the list. " + ESCAPE_HINT;
    }

    public String helpText() {
        var lines = byName.values().stream()
                .sorted(Comparator.comparing(SlashCommand::name))
                .map(SlashCommand::help)
                .toList();
        return "Commands: " + String.join(" · ", lines) + " · " + ESCAPE_HINT;
    }

    public List<String> names() {
        return byName.keySet().stream().sorted().toList();
    }
}
