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
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

@Singleton
public class PollCommand implements SlashCommand {

    private final MessageService messageService;
    private final PollService pollService;

    public PollCommand(MessageService messageService, PollService pollService) {
        this.messageService = messageService;
        this.pollService = pollService;
    }

    @Override public String name() { return "poll"; }
    @Override public String help() { return "/poll Question? | Option A | Option B [| ...]"; }

    @Override
    @Transactional
    public SlashCommandResult execute(Channel channel, User author, String args) {
        var parts = parsePipeSeparated(args);
        if (parts.size() < 3) {
            throw new IllegalArgumentException(
                    "Usage: " + help() + " (need a question and at least 2 options)");
        }
        if (parts.size() - 1 > PollService.MAX_OPTIONS) {
            throw new IllegalArgumentException("Too many options (max " + PollService.MAX_OPTIONS + ")");
        }
        var question = parts.get(0);
        var options = parts.subList(1, parts.size());
        var body = bodyFor(question);
        var saved = messageService.postWithMentions(channel, author, body).message();
        pollService.create(saved, question, options);
        return SlashCommandResult.handled(saved);
    }

    public static String bodyFor(String question) {
        return "📊 **Poll:** " + question;
    }

    public record ParsedPoll(String question, List<String> options) {}

    public static @Nullable ParsedPoll parseEditedCommand(@Nullable String body) {
        if (body == null) return null;
        var trimmed = body.strip();
        if (!trimmed.regionMatches(true, 0, "/poll", 0, 5)) return null;
        if (trimmed.length() > 5 && !Character.isWhitespace(trimmed.charAt(5))) return null;
        var parts = parsePipeSeparated(trimmed.substring(5).strip());
        if (parts.size() < 3) {
            throw new IllegalArgumentException(
                    "Usage: /poll Question? | Option A | Option B (need a question and at least 2 options)");
        }
        return new ParsedPoll(parts.get(0), List.copyOf(parts.subList(1, parts.size())));
    }

    public static List<String> parsePipeSeparated(@Nullable String args) {
        if (args == null || args.isBlank()) return List.of();
        var out = new ArrayList<String>();
        var sb = new StringBuilder();
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if (c == '\\' && i + 1 < args.length() && args.charAt(i + 1) == '|') {
                sb.append('|');
                i++;
                continue;
            }
            if (c == '|') {
                var part = sb.toString().trim();
                if (!part.isEmpty()) out.add(part);
                sb.setLength(0);
                continue;
            }
            sb.append(c);
        }
        var tail = sb.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }
}
