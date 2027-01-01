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

package ai.intellistream.chat.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies exact parity between {@link MentionService#extractHandles(String)} (with its fast path)
 * and the full CommonMark AST walk ({@link MentionService#extractHandlesViaAst(String)}) across
 * formatted mentions, links, tables, blockquotes, forwards, code blocks, and HTML comments.
 */
class MentionServiceParityTest {

    @Test
    void extractHandlesMatchesAstWalkAcrossAllMarkdownConstructs() {
        var mentions = new MentionService(null, null, null, null, null);

        // Plain messages without Markdown syntax use the zero-AST fast path
        assertThat(MentionService.hasPotentialMarkdown("Hey @alice and @bob-2, check this!")).isFalse();
        assertThat(mentions.extractHandles("Hey @alice and @bob-2, check this!"))
                .containsExactly("alice", "bob-2");

        // All Markdown-formatted, link, table, forward, code, and HTML cases must match AST 100%
        List<String> cases = List.of(
                "**@alice**",
                "*@alice*",
                "_@alice_",
                "__hey @alice__",
                "**@channel**",
                ">@alice",
                "> **@author** [wrote](/channels/1?msg=42):\n> hello",
                "|@alice|@bob|\n|---|---|\n|1|2|",
                "\\@alice",
                "[x](@alice)",
                "[docs](/x \"ask @alice\")",
                "Ping `@alice` and @real_user",
                "~~~\n@fenced\n~~~\n@outside",
                "    @indented\n@visible",
                "<!-- @commented -->\n@shown",
                "Email user@example.com should not match but @alice should",
                "Parenthesized (@alice) and [@bob] should match"
        );
        for (String body : cases) {
            assertThat(mentions.extractHandles(body))
                    .as("Parity mismatch for input: %s", body)
                    .containsExactlyElementsOf(mentions.extractHandlesViaAst(body));
        }

        // Spot-check critical individual assertions
        assertThat(mentions.extractHandles("**@alice**")).containsExactly("alice");
        assertThat(mentions.extractHandles("__hey @alice__")).containsExactly("alice");
        assertThat(mentions.extractHandles("**@channel**")).containsExactly("channel");
        assertThat(mentions.extractHandles("> **@author** [wrote](/channels/1?msg=42):")).containsExactly("author");
        assertThat(mentions.extractHandles("|@alice|@bob|\n|---|---|\n|1|2|")).containsExactly("alice", "bob");
        assertThat(mentions.extractHandles("[x](@alice)")).isEmpty();
        assertThat(mentions.extractHandles("[docs](/x \"ask @alice\")")).isEmpty();
    }
}
