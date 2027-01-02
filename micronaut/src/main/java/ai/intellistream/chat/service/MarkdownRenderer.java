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

import jakarta.inject.Singleton;
import org.commonmark.ext.autolink.AutolinkExtension;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.jspecify.annotations.Nullable;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;
import org.jsoup.select.Evaluator;
import org.jsoup.select.QueryParser;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Server-side CommonMark + GFM + Jsoup Markdown renderer matching Spring's {@code MarkdownRenderer}
 * verbatim: strips {@code <span>} before mention decoration (preventing raw-HTML mention spoofing),
 * restricts {@code <pre>}/{@code <code>} classes strictly to {@code language-*} (including
 * {@code language-mermaid}), hardens links with {@code rel="noopener noreferrer nofollow"
 * target="_blank"}, and uses a sub-microsecond fast path for plain single-line prose.
 */
@Singleton
public class MarkdownRenderer {

    private static final Pattern SAFE_CODE_CLASS = Pattern.compile("^language-[A-Za-z0-9+#_.-]{1,40}$");
    private static final Pattern BROADCAST_WORD = Pattern.compile("(?i)@(?:channel|here|everyone)\\b");
    private static final Evaluator CODE_WITH_CLASS = QueryParser.parse("pre[class], code[class]");
    private static final Evaluator LINK_WITH_HREF = QueryParser.parse("a[href]");

    private final Parser parser;
    private final HtmlRenderer renderer;
    private final Cleaner cleaner;
    private final MentionService mentionService;

    public enum Room { CHANNEL, CONVERSATION }

    public MarkdownRenderer(MentionService mentionService) {
        this.mentionService = mentionService;
        var extensions = List.of(TablesExtension.create(), AutolinkExtension.create(),
                StrikethroughExtension.create());
        this.parser = Parser.builder().extensions(extensions).build();
        this.renderer = HtmlRenderer.builder().extensions(extensions).build();
        var safelist = Safelist.basic()
                .removeTags("span")
                .addTags("h1", "h2", "h3", "h4", "h5", "h6", "pre", "table", "thead", "tbody", "tr", "th", "td", "del")
                .addAttributes("a", "rel", "target")
                .addAttributes("code", "class")
                .addAttributes("pre", "class");
        this.cleaner = new Cleaner(safelist);
    }

    public String render(long tenantId, @Nullable String markdown) {
        return render(tenantId, markdown, Room.CHANNEL);
    }

    public String render(@Nullable String markdown, Set<String> knownUsernames) {
        return render(markdown, knownUsernames, Room.CHANNEL);
    }

    public String renderInConversation(long tenantId, @Nullable String markdown) {
        return render(tenantId, markdown, Room.CONVERSATION);
    }

    public String renderInConversation(@Nullable String markdown, Set<String> knownUsernames) {
        return render(markdown, knownUsernames, Room.CONVERSATION);
    }

    public Set<String> resolveMentionUsernames(long tenantId, Collection<String> bodies) {
        return mentionService.resolveUsernamesBatch(tenantId, bodies);
    }

    public String render(long tenantId, @Nullable String markdown, Room room) {
        String hardened = toSafeHtml(markdown);
        if (hardened.isEmpty() || hardened.indexOf('@') < 0) return hardened;
        return decorateMentions(hardened, mentionService.resolvedUsernames(tenantId, markdown), room);
    }

    public String render(@Nullable String markdown, @Nullable Set<String> knownUsernames, Room room) {
        String hardened = toSafeHtml(markdown);
        if (hardened.isEmpty()) return hardened;
        return decorateMentions(hardened, knownUsernames == null ? Set.of() : knownUsernames, room);
    }

    public String renderDocument(@Nullable String markdown) {
        return toSafeHtml(markdown);
    }

    private String toSafeHtml(@Nullable String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        if (!markdown.startsWith("    ") && !markdown.startsWith("\t")) {
            String trimmed = markdown.trim();
            if (isPlainTextFastPath(trimmed)) {
                return "<p>" + trimmed + "</p>";
            }
        }
        var node = parser.parse(markdown);
        String rawHtml = renderer.render(node);
        Document dirty = Jsoup.parseBodyFragment(rawHtml);
        Document cleanDoc = cleaner.clean(dirty);
        for (Element el : cleanDoc.select(CODE_WITH_CLASS)) {
            var kept = new ArrayList<String>(2);
            for (String token : el.className().split("\\s+")) {
                if (SAFE_CODE_CLASS.matcher(token).matches()) {
                    kept.add(token);
                }
            }
            if (kept.isEmpty()) {
                el.removeAttr("class");
            } else {
                el.attr("class", String.join(" ", kept));
            }
        }
        for (Element a : cleanDoc.select(LINK_WITH_HREF)) {
            a.attr("rel", "noopener noreferrer nofollow");
            a.attr("target", "_blank");
        }
        return cleanDoc.body().html();
    }

    static boolean isPlainTextFastPath(String trimmed) {
        int len = trimmed.length();
        boolean leadingDigits = len > 0 && trimmed.charAt(0) >= '0' && trimmed.charAt(0) <= '9';
        for (int i = 0; i < len; i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
            switch (c) {
                case '*', '_', '`', '~', '[', ']', '<', '>', '&', '\\', '#', '|', ':', '/',
                     '-', '+', '=', '@', '"' -> { return false; }
                case '!' -> {
                    // Only `![` starts image syntax in CommonMark; standalone `!` is plain text.
                    if (i + 1 < len && trimmed.charAt(i + 1) == '[') return false;
                }
                case '.', ')' -> {
                    if (leadingDigits) return false;
                    if (c == '.' && i >= 3
                            && (trimmed.charAt(i - 3) == 'w' || trimmed.charAt(i - 3) == 'W')
                            && (trimmed.charAt(i - 2) == 'w' || trimmed.charAt(i - 2) == 'W')
                            && (trimmed.charAt(i - 1) == 'w' || trimmed.charAt(i - 1) == 'W')) {
                        return false;
                    }
                }
                default -> {
                    if (leadingDigits && (c < '0' || c > '9')) leadingDigits = false;
                }
            }
        }
        return true;
    }

    private String decorateMentions(String html, Set<String> knownUsernames, Room room) {
        if (html == null || html.indexOf('@') < 0) return html;
        if (knownUsernames.isEmpty() && !BROADCAST_WORD.matcher(html).find()) return html;
        Document doc = Jsoup.parseBodyFragment(html);
        decorateRecursively(doc.body(), knownUsernames, room);
        return doc.body().html();
    }

    private void decorateRecursively(Element parent, Set<String> known, Room room) {
        var children = parent.childNodes();
        for (int i = 0; i < children.size(); i++) {
            var node = children.get(i);
            if (node instanceof TextNode tn) {
                var newNodes = decorateTextNodes(tn.getWholeText(), known, room);
                if (newNodes != null) {
                    tn.remove();
                    for (int j = 0; j < newNodes.size(); j++) {
                        parent.insertChildren(i + j, newNodes.get(j));
                    }
                    children = parent.childNodes();
                    i += newNodes.size() - 1;
                }
            } else if (node instanceof Element el) {
                String tag = el.tagName().toLowerCase(Locale.ROOT);
                if (!tag.equals("code") && !tag.equals("pre") && !tag.equals("a") && !tag.equals("span")) {
                    decorateRecursively(el, known, room);
                }
            }
        }
    }

    private @Nullable List<Node> decorateTextNodes(String text, Set<String> known, Room room) {
        if (text.indexOf('@') < 0) return null;
        Matcher m = MentionService.MENTION.matcher(text);
        if (!m.find()) return null;
        m.reset();
        var nodes = new ArrayList<Node>();
        int last = 0;
        boolean changed = false;
        while (m.find()) {
            String handle = m.group(1);
            String lower = handle.toLowerCase(Locale.ROOT);
            var broadcast = MentionService.broadcastFor(lower);
            boolean isKnownUser = broadcast == null && known.contains(lower);
            if (broadcast == null && !isKnownUser) continue;

            if (m.start() > last) {
                nodes.add(new TextNode(text.substring(last, m.start())));
            }
            int atIdx = text.indexOf('@', m.start());
            if (atIdx > m.start()) {
                nodes.add(new TextNode(text.substring(m.start(), atIdx)));
            }
            var span = new Element("span");
            if (broadcast != null) {
                span.attr("class", "mention mention-broadcast");
                span.attr("data-mention", broadcast.audience().handle());
                span.attr("title", broadcastTitle(broadcast, lower, room));
            } else {
                span.attr("class", "mention");
                span.attr("data-username", lower);
            }
            span.text("@" + handle);
            nodes.add(span);
            last = m.end();
            changed = true;
        }
        if (!changed) return null;
        if (last < text.length()) {
            nodes.add(new TextNode(text.substring(last)));
        }
        return nodes;
    }

    private static String broadcastTitle(MentionService.Broadcast broadcast, String lower, Room room) {
        boolean inConv = room == Room.CONVERSATION;
        if (broadcast == MentionService.Broadcast.HERE) {
            return inConv
                    ? "Notifies the people here who are online right now"
                    : "Notifies online members of this channel";
        }
        String base = inConv
                ? "Notifies everyone in this conversation"
                : "Notifies every member of this channel";
        return "everyone".equals(lower) ? base + " (works like @channel)" : base;
    }
}
