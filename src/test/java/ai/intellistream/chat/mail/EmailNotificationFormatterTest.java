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

package ai.intellistream.chat.mail;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EmailNotificationFormatterTest {

    @Test
    void formatsDefaultSubjectSnippetsAndLink() {
        var snippets = List.of(
                new EmailNotificationFormatter.Snippet("Alice", "alice", "Hello team!",
                        Instant.parse("2026-12-09T10:00:00Z")),
                new EmailNotificationFormatter.Snippet("Bob", "bob", "Check the deploy",
                        Instant.parse("2026-12-09T10:02:00Z")));

        var email = EmailNotificationFormatter.format(
                MailProperties.DEFAULT_SUBJECT,
                "IntelliStream Chat",
                42L,
                "engineering",
                5L,
                false,
                snippets,
                ZoneId.of("Europe/Oslo"),
                "https://chat.example.com/");

        assertThat(email.subject()).isEqualTo("[IntelliStream Chat] 5 unread in #engineering");
        assertThat(email.textBody())
                .contains("5 unread messages in #engineering")
                .contains("Alice (2026-12-09 11:00): Hello team!")
                .contains("... and 3 more.")
                .contains("https://chat.example.com/channels/42");
        assertThat(email.htmlBody())
                .contains("5 unread messages in #engineering")
                .contains("href=\"https://chat.example.com/channels/42\"")
                .contains("Hello team!");
    }

    @Test
    void stripsHeaderInjectionEscapesHtmlAndRejectsJavascriptBaseUrl() {
        var snippets = List.of(
                new EmailNotificationFormatter.Snippet("<b>Eve</b>", "eve", "<script>alert(1)</script>",
                        Instant.parse("2026-12-09T10:00:00Z")));

        var email = EmailNotificationFormatter.format(
                "[{app}] {count} {unit} in #{channel}",
                "Chat\r\nBcc: victim@example.com",
                7L,
                "ops\nSubject: forged",
                1L,
                true,
                snippets,
                ZoneId.of("UTC"),
                "javascript:alert(1)");

        assertThat(email.subject()).doesNotContain("\r").doesNotContain("\n");
        assertThat(email.subject()).contains("1 mention");
        assertThat(email.htmlBody())
                .doesNotContain("<script>")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;")
                .contains("&lt;b&gt;Eve&lt;/b&gt;")
                .doesNotContain("javascript:");
    }

    @Test
    void doesNotCascadePlaceholdersHandlesEmojiTruncationAndInvalidBaseUrl() {
        // Place 219 ASCII chars before a 2-char surrogate-pair emoji (U+1F680) so char index 220 lands mid-pair.
        String longWithEmoji = "a".repeat(218) + "\uD83D\uDE80" + "trailing text";
        var snippets = List.of(
                new EmailNotificationFormatter.Snippet("Alice", "alice", longWithEmoji,
                        Instant.parse("2026-12-09T10:00:00Z")));

        var email = EmailNotificationFormatter.format(
                "[{app}] {count} {unit} in #{channel}",
                "Chat-{channel}",
                9L,
                "ops-{count}-{unit}",
                3L,
                false,
                snippets,
                ZoneId.of("UTC"),
                "https://");

        // Single-pass replacement: placeholder-like text inside values is never re-expanded.
        assertThat(email.subject()).isEqualTo("[Chat-{channel}] 3 messages in #ops-{count}-{unit}");
        // Hostless baseUrl is rejected cleanly.
        assertThat(email.textBody()).doesNotContain("Open #");
        assertThat(email.htmlBody()).doesNotContain("<a href=");
        // No dangling high surrogate before the ellipsis.
        for (int i = 0; i < email.textBody().length(); i++) {
            char ch = email.textBody().charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertThat(i + 1).isLessThan(email.textBody().length());
                assertThat(Character.isLowSurrogate(email.textBody().charAt(i + 1))).isTrue();
            }
        }

        // Control-character-only app title and channel name fall back to safe defaults.
        var fallback = EmailNotificationFormatter.format(
                MailProperties.DEFAULT_SUBJECT,
                "\u0000\r\n",
                10L,
                "\u0007\n",
                1L,
                false,
                List.of(),
                ZoneId.of("UTC"),
                "");
        assertThat(fallback.subject()).isEqualTo("[IntelliStream Chat] 1 unread in #channel");
    }

    @Test
    void formatsSelfDirectMessageWithConversationUrlAndNoHashPrefix() {
        var snippets = List.of(
                new EmailNotificationFormatter.Snippet("Alice", "alice", "Build #42 finished!",
                        Instant.parse("2026-12-09T12:00:00Z")));
        var email = EmailNotificationFormatter.formatSelfDirectMessage(
                MailProperties.DEFAULT_SUBJECT,
                "IntelliStream Chat",
                77L,
                1L,
                snippets,
                ZoneId.of("UTC"),
                "https://chat.example.com");

        assertThat(email.subject())
                .isEqualTo("[IntelliStream Chat] 1 unread in Direct message (You)")
                .doesNotContain("#Direct message");
        assertThat(email.textBody())
                .contains("1 unread message in Direct message (You)")
                .contains("Build #42 finished!")
                .contains("https://chat.example.com/conversations/77")
                .contains("in your Profile")
                .doesNotContain("Channel settings");
        assertThat(email.htmlBody())
                .contains("https://chat.example.com/conversations/77")
                .contains("Open Direct message (You)")
                .contains("in your Profile")
                .doesNotContain("Channel settings");
    }
}
