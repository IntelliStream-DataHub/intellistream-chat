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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Static guard against the history-scroll jump bug in message feeds.
 *
 * <p>Attachment and link-preview images render with {@code loading="lazy"}. On initial page load
 * and live message appends, images near the top of the list are still incomplete — they only load
 * once the reader scrolls up into history. Attaching an unconditional scroll-to-bottom callback
 * ({@code scrollToBottom}, {@code stickToTail}, raw {@code scrollTop = scrollHeight}, or
 * {@code scrollIntoView}) to {@code img}'s {@code load}/{@code error} events or delayed initial
 * timers throws the reader back to the newest message mid-history.
 *
 * <p>Both feeds ({@code chat/index.js} and {@code conversation.js}) must gate late scroll-to-tail
 * callbacks on {@code followingTail} ({@code stickIfFollowingTail}) and guard against
 * {@code stickToTail}'s own queued {@code scroll} event.
 */
class FeedImageScrollGuardTest {

    private static final Path JS = Path.of("src/main/resources/static/js");

    private static final List<String> FEED_SCRIPTS = List.of(
            "chat/index.js",
            "conversation.js");

    /** Forbids passing unconditional scroll-to-bottom callbacks to img load/error listeners. */
    private static final Pattern UNCONDITIONAL_IMG_SCROLL =
            Pattern.compile("img\\.addEventListener\\s*\\(\\s*['\"](?:load|error)['\"]\\s*,\\s*+(?!stickIfFollowingTail\\b|settle\\b|\\(\\)\\s*=>\\s*img\\.remove\\(\\))");

    /** Forbids passing unconditional stickToTail/scrollToBottom to deferred timers. */
    private static final Pattern UNCONDITIONAL_TIMER_SCROLL =
            Pattern.compile("(?:requestAnimationFrame|setTimeout)\\s*\\(\\s*(?:scrollToBottom|stickToTail)\\b");

    private static String codeOnly(String src) {
        return src.lines()
                .filter(line -> {
                    var trimmed = line.stripLeading();
                    return !trimmed.startsWith("//") && !trimmed.startsWith("/*") && !trimmed.startsWith("*");
                })
                .collect(Collectors.joining("\n"));
    }

    private static String block(String code, String marker) {
        int start = code.indexOf(marker);
        assertThat(start).as("expected marker '%s'", marker).isGreaterThanOrEqualTo(0);
        int end = code.indexOf("};", start);
        assertThat(end).as("expected closing '};' for '%s'", marker).isGreaterThan(start);
        return code.substring(start, end + 2);
    }

    @Test
    void feedScriptsNeverAttachUnconditionalScrollToBottomOnImageLoadOrTimers() throws IOException {
        for (var script : FEED_SCRIPTS) {
            var code = codeOnly(Files.readString(JS.resolve(script)));
            assertThat(UNCONDITIONAL_IMG_SCROLL.matcher(code).find())
                    .as("%s must only wire img load/error listeners to stickIfFollowingTail or settle", script)
                    .isFalse();
            assertThat(UNCONDITIONAL_TIMER_SCROLL.matcher(code).find())
                    .as("%s must not schedule unconditional scrollToBottom/stickToTail via rAF/setTimeout", script)
                    .isFalse();
            assertThat(code)
                    .as("%s must track followingTail and stuckScrollTop", script)
                    .contains("let followingTail")
                    .contains("let stuckScrollTop");

            var helper = block(code, "const stickToBottomThroughImageLoads =");
            assertThat(helper)
                    .as("%s stickToBottomThroughImageLoads must wire both load and error to stickIfFollowingTail", script)
                    .contains("img.addEventListener('load', stickIfFollowingTail, { once: true })")
                    .contains("img.addEventListener('error', stickIfFollowingTail, { once: true })");
        }
    }

    @Test
    void safariScrollAnchorFallbackSkipsFixedBoxImagesAndGuardsDetachedNodes() throws IOException {
        for (var script : FEED_SCRIPTS) {
            var code = codeOnly(Files.readString(JS.resolve(script)));
            var helper = block(code, "const holdViewThroughImageLoads =");
            assertThat(code)
                    .as("%s must define FLOW_IMAGE_SELECTOR excluding fixed-box avatars", script)
                    .contains("FLOW_IMAGE_SELECTOR");
            assertThat(helper)
                    .as("%s holdViewThroughImageLoads must guard img.isConnected and compare pre-growth bottom", script)
                    .contains("FLOW_IMAGE_SELECTOR")
                    .contains("if (!img.isConnected) return;")
                    .contains("img.getBoundingClientRect().bottom - grown <= messagesEl.getBoundingClientRect().top");
        }
    }
}
