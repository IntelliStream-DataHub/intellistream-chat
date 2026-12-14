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

import org.commonmark.ext.autolink.AutolinkExtension;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;
import org.jsoup.safety.Safelist;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class MarkdownRenderer {

    /**
     * Only CommonMark's fenced-code language marker (including {@code language-mermaid}, which
     * {@code chat-kit.js} selects on) may survive on {@code <pre>}/{@code <code>}. Arbitrary class
     * names from raw HTML would let a message inject the application's own layout/modal classes.
     */
    private static final Pattern SAFE_CODE_CLASS = Pattern.compile("^language-[A-Za-z0-9+#_.-]{1,40}$");

    private final Parser parser;
    private final HtmlRenderer renderer;
    private final Safelist safelist;
    private final MentionService mentionService;

    @Autowired
    public MarkdownRenderer(MentionService mentionService) {
        this.mentionService = mentionService;
        // Strikethrough is not optional decoration: the composer toolbar has always had an S
        // button that wraps the selection in ~~, so without the extension the app shipped a
        // control that produced literal tildes in the rendered message.
        var extensions = List.of(TablesExtension.create(), AutolinkExtension.create(),
                StrikethroughExtension.create());
        this.parser = Parser.builder().extensions(extensions).build();
        this.renderer = HtmlRenderer.builder().extensions(extensions).build();
        // NB: `span` is deliberately stripped (removeTags — Safelist.basic() allows it by default).
        // Mention spans are added by decorateMentions() AFTER this clean, so a user can't hand-write
        // <span class="mention" data-username="admin"> in raw markdown to forge a mention of someone
        // they didn't actually @-mention (N29).
        this.safelist = Safelist.basic()
                .removeTags("span")
                // `del` carries the strikethrough extension's output. Safelist.basic() allows
                // `strike` but not `del`, so without this the sanitizer would quietly remove
                // the very markup the extension was added to produce.
                .addTags("h1", "h2", "h3", "h4", "h5", "h6", "pre", "table", "thead", "tbody", "tr", "th", "td", "del")
                .addAttributes("a", "rel", "target")
                .addAttributes("code", "class")
                .addAttributes("pre", "class");
    }

    /**
     * Which room the rendered message is in. It changes exactly one thing — the hover text on a
     * broadcast mention pill, which has to name the audience it actually reached — and it is an
     * argument rather than a second renderer because everything else about rendering is identical
     * and a second implementation of Markdown-plus-sanitiser is not something this codebase should
     * have two of.
     */
    public enum Room {
        /** A channel: {@code @channel} reaches its members via {@code message_mentions}. */
        CHANNEL,
        /** A direct or group conversation: {@code @channel} reaches everyone in it. */
        CONVERSATION
    }

    public String render(String markdown) {
        return render(markdown, Room.CHANNEL);
    }

    /** Render with a pre-resolved set of lower-cased existing usernames (0 DB queries). */
    public String render(String markdown, Set<String> knownUsernames) {
        return render(markdown, knownUsernames, Room.CHANNEL);
    }

    /** As {@link #render(String)}, for a message in a direct or group conversation. */
    public String renderInConversation(String markdown) {
        return render(markdown, Room.CONVERSATION);
    }

    /** Conversation render with a pre-resolved set of lower-cased existing usernames (0 DB queries). */
    public String renderInConversation(String markdown, Set<String> knownUsernames) {
        return render(markdown, knownUsernames, Room.CONVERSATION);
    }

    /** Batch-resolve all distinct existing {@code @handle} usernames across a page of bodies in 1 query. */
    public Set<String> resolveMentionUsernames(java.util.Collection<String> bodies) {
        return mentionService.resolveUsernamesBatch(bodies);
    }

    public String render(String markdown, Room room) {
        var hardened = toSafeHtml(markdown);
        if (hardened.isEmpty()) return hardened;
        if (hardened.indexOf('@') < 0) return hardened;
        return decorateMentions(hardened, mentionService.resolvedUsernames(markdown), room);
    }

    public String render(String markdown, Set<String> knownUsernames, Room room) {
        var hardened = toSafeHtml(markdown);
        if (hardened.isEmpty()) return hardened;
        return decorateMentions(hardened, knownUsernames == null ? Set.of() : knownUsernames, room);
    }

    /**
     * As {@link #render(String)}, for markdown that is <b>not</b> a message — today the rendered
     * preview of an uploaded {@code .md} file (see
     * {@link ai.intellistream.chat.attachments.MarkdownAttachments}).
     *
     * <p>Same parse, same safelist, same hardened anchors; what it leaves out is the mention pass,
     * for two reasons. An {@code @name} in a file notified nobody — nothing wrote a
     * {@code message_mentions} row for it — so painting it as a mention pill would be the UI
     * claiming something untrue. And the pass costs one user lookup per distinct handle in the
     * text, which is a fine price for a chat message and a bad one for a document that may hold
     * thousands.
     */
    public String renderDocument(String markdown) {
        return toSafeHtml(markdown);
    }

    /** CommonMark, then the safelist, then hardened anchors. Everything the two paths share. */
    private String toSafeHtml(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        // Fast path for plain single-line prose with no Markdown, HTML, entity, URL, or mention
        // trigger characters — skips CommonMark AST + Jsoup DOM build/clean (~230 µs -> <1 µs).
        // Preserve CommonMark's 4-space/tab indented code blocks by refusing them before trimming.
        if (!markdown.startsWith("    ") && !markdown.startsWith("\t")) {
            var trimmed = markdown.trim();
            if (isPlainTextFastPath(trimmed)) {
                return "<p>" + trimmed + "</p>";
            }
        }
        var node = parser.parse(markdown);
        var rawHtml = renderer.render(node);
        // Single Jsoup parse + clean + anchor hardening pass (avoids a second parse for links).
        var dirty = Jsoup.parseBodyFragment(rawHtml);
        var cleanDoc = new org.jsoup.safety.Cleaner(safelist).clean(dirty);
        for (var el : cleanDoc.select("pre[class], code[class]")) {
            var kept = new java.util.ArrayList<String>();
            for (var token : el.className().split("\\s+")) {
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
        for (var a : cleanDoc.select("a[href]")) {
            a.attr("rel", "noopener noreferrer nofollow");
            a.attr("target", "_blank");
        }
        return cleanDoc.body().html();
    }

    /**
     * True iff {@code trimmed} (non-empty) is guaranteed to render identically to
     * {@code "<p>" + trimmed + "</p>"} under CommonMark (+ GFM tables, autolink, strikethrough)
     * and the Jsoup safelist: single line, no HTML/entity/markdown syntax, no URL/email markers.
     */
    private static boolean isPlainTextFastPath(String trimmed) {
        int len = trimmed.length();
        boolean leadingDigits = len > 0 && trimmed.charAt(0) >= '0' && trimmed.charAt(0) <= '9';
        for (int i = 0; i < len; i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) return false; // newlines, tabs, control chars
            switch (c) {
                case '*', '_', '`', '~', '[', ']', '<', '>', '&', '\\', '#', '|', '!', ':', '/',
                     '-', '+', '=', '@', '"', '\'' -> { return false; }
                case '.', ')' -> {
                    // Ordered list prefix ("1. foo" / "1) foo") or "www.example.com" autolink.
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
                var tag = el.tagName().toLowerCase();
                if (!tag.equals("code") && !tag.equals("pre") && !tag.equals("a") && !tag.equals("span")) {
                    decorateRecursively(el, known, room);
                }
            }
        }
    }

    /** Build Jsoup TextNode / Element("span") nodes directly without re-parsing HTML per text node. */
    private java.util.List<org.jsoup.nodes.Node> decorateTextNodes(String text, Set<String> known, Room room) {
        if (text.indexOf('@') < 0) return null;
        Matcher m = MentionService.MENTION.matcher(text);
        if (!m.find()) return null;
        m.reset();
        var nodes = new java.util.ArrayList<org.jsoup.nodes.Node>();
        int last = 0;
        boolean changed = false;
        while (m.find()) {
            var handle = m.group(1);
            var lower = handle.toLowerCase();
            var broadcast = MentionService.broadcastFor(lower);
            boolean isKnownUser = broadcast == null && known.contains(lower);
            if (broadcast == null && !isKnownUser) continue;

            if (m.start() > last) {
                nodes.add(new TextNode(text.substring(last, m.start())));
            }
            // Group 1 starts right after '@'; preserve any leading boundary character matched by MENTION.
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

    private String decorateText(String text, Set<String> known, Room room) {
        Matcher m = MentionService.MENTION.matcher(text);
        if (!m.find()) return null;
        m.reset();
        var sb = new StringBuilder();
        int last = 0;
        boolean any = false;
        while (m.find()) {
            var handle = m.group(1);
            var lc = handle.toLowerCase();
            var broadcast = MentionService.broadcastFor(lc);
            if (broadcast == null && !known.contains(lc)) continue;
            sb.append(escape(text, last, m.start()));
            if (broadcast != null) {
                // data-mention carries the *audience*, not the word typed, so a client reading it
                // sees that @everyone reached the channel. The title says the same thing in prose,
                // because "@everyone behaves as @channel here" is a decision the reader of the
                // message is entitled to see rather than a convention they have to know.
                sb.append("<span class=\"mention mention-broadcast\" data-mention=\"")
                  .append(broadcast.audience().handle()).append("\" title=\"")
                  .append(escapeAttr(broadcastTitle(broadcast, room))).append("\">@")
                  .append(escapeText(handle)).append("</span>");
            } else {
                sb.append("<span class=\"mention\" data-username=\"").append(escapeAttr(handle)).append("\">@")
                  .append(escapeText(handle)).append("</span>");
            }
            last = m.end();
            any = true;
        }
        if (!any) return null;
        sb.append(escape(text, last, text.length()));
        return sb.toString();
    }

    /**
     * Whether the rendered HTML could contain a broadcast handle at all. Deliberately loose — it can
     * match inside a code span, which the tree walk then correctly declines to decorate (N21) — its
     * only job is to keep a body with an '@' and no mention from paying for a parse.
     */
    private static final Pattern BROADCAST_WORD =
            Pattern.compile("(?i)@(?:channel|here|everyone)\\b");

    /**
     * Hover text for a broadcast pill: what this handle, in this room, actually reached.
     *
     * <p>It used to say "channel" everywhere, and in a direct message that was two lies at once —
     * there is no channel, and nothing was notified, because {@code message_mentions} is
     * channel-only. The second half is no longer true: a conversation needs no fan-out table to
     * answer "who is everyone here", since {@code ConversationAlertPublisher} is already iterating
     * exactly that set, so {@code @channel} in a group DM reaches everyone in it. The wording had to
     * follow, because a pill that names the wrong room is the first thing a reader will disbelieve.
     */
    private static String broadcastTitle(MentionService.Broadcast broadcast, Room room) {
        if (room == Room.CONVERSATION) {
            return switch (broadcast) {
                case CHANNEL -> "Notifies everyone in this conversation";
                case HERE -> "Notifies the people here who are online right now";
                case EVERYONE -> "@everyone works like @channel here: it notifies everyone in this conversation";
            };
        }
        return switch (broadcast) {
            case CHANNEL -> "Notifies every member of this channel";
            case HERE -> "Notifies the members who are online right now";
            case EVERYONE -> "@everyone works like @channel here: it notifies every member of this channel";
        };
    }

    private static String escape(String s, int from, int to) { return escapeText(s.substring(from, to)); }
    private static String escapeText(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
    private static String escapeAttr(String s) {
        return escapeText(s).replace("\"", "&quot;");
    }
}
