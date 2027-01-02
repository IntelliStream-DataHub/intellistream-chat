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

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Formats subject, plain-text, and HTML bodies for unread channel and self-DM email digests. */
public final class EmailNotificationFormatter {

    private static final int SNIPPET_MAX_CHARS = 220;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern HEADER_UNSAFE = Pattern.compile("[\\r\\n\\u0000-\\u001F\\u007F]+");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(app|channel|count|unit)}");
    private static final DateTimeFormatter SNIPPET_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private EmailNotificationFormatter() {}

    public record Snippet(@Nullable String authorDisplayName, @Nullable String authorUsername,
                          @Nullable String bodyMarkdown, @Nullable Instant createdAt) {}

    public record FormattedEmail(String subject, String textBody, String htmlBody) {}

    public static FormattedEmail format(@Nullable String subjectTemplate,
                                        @Nullable String appTitle,
                                        Long channelId,
                                        @Nullable String channelName,
                                        long unreadCount,
                                        boolean mentionsOnly,
                                        @Nullable List<Snippet> snippets,
                                        @Nullable ZoneId recipientZone,
                                        @Nullable String baseUrl) {
        var sanitizedApp = sanitizeHeader(appTitle);
        var safeApp = sanitizedApp.isEmpty() ? "IntelliStream Chat" : sanitizedApp;
        var sanitizedChannel = sanitizeHeader(channelName);
        var safeChannel = sanitizedChannel.isEmpty() ? "channel" : sanitizedChannel;
        var unit = mentionsOnly
                ? (unreadCount == 1 ? "mention" : "mentions")
                : (unreadCount == 1 ? "message" : "messages");
        var sanitizedTemplate = sanitizeHeader(subjectTemplate);
        var template = sanitizedTemplate.isEmpty() ? MailProperties.DEFAULT_SUBJECT : sanitizedTemplate;
        var subject = sanitizeHeader(replacePlaceholders(template, safeApp, safeChannel, unreadCount, unit));

        var channelUrl = buildChannelUrl(baseUrl, channelId);
        var zone = recipientZone != null ? recipientZone : ZoneId.of("UTC");

        var text = buildPlainText(safeApp, "#" + safeChannel, unreadCount, unit, snippets, zone, channelUrl, true);
        var html = buildHtml(safeApp, "#" + safeChannel, unreadCount, unit, snippets, zone, channelUrl, true);
        return new FormattedEmail(subject, text, html);
    }

    public static FormattedEmail formatSelfDirectMessage(@Nullable String subjectTemplate,
                                                         @Nullable String appTitle,
                                                         Long conversationId,
                                                         long unreadCount,
                                                         @Nullable List<Snippet> snippets,
                                                         @Nullable ZoneId recipientZone,
                                                         @Nullable String baseUrl) {
        var sanitizedApp = sanitizeHeader(appTitle);
        var safeApp = sanitizedApp.isEmpty() ? "IntelliStream Chat" : sanitizedApp;
        var label = "Direct message (You)";
        var unit = unreadCount == 1 ? "message" : "messages";
        var sanitizedTemplate = sanitizeHeader(subjectTemplate);
        var template = sanitizedTemplate.isEmpty() ? MailProperties.DEFAULT_SUBJECT : sanitizedTemplate;
        var subject = sanitizeHeader(replacePlaceholders(template, safeApp, label, unreadCount, unit))
                .replace("#" + label, label);

        var conversationUrl = buildRoomUrl(baseUrl, "/conversations/", conversationId);
        var zone = recipientZone != null ? recipientZone : ZoneId.of("UTC");

        var text = buildPlainText(safeApp, label, unreadCount, unit, snippets, zone, conversationUrl, false);
        var html = buildHtml(safeApp, label, unreadCount, unit, snippets, zone, conversationUrl, false);
        return new FormattedEmail(subject, text, html);
    }

    private static String buildPlainText(String app, String roomLabel, long unreadCount, String unit,
                                         @Nullable List<Snippet> snippets, ZoneId zone,
                                         @Nullable String roomUrl, boolean isChannel) {
        var sb = new StringBuilder();
        sb.append("You have ").append(unreadCount).append(" unread ").append(unit)
                .append(" in ").append(roomLabel).append(" on ").append(app).append(".\n\n");
        if (snippets != null && !snippets.isEmpty()) {
            for (var s : snippets) {
                var who = authorLabel(s);
                var when = s.createdAt() != null ? SNIPPET_TIME.format(s.createdAt().atZone(zone)) : "";
                sb.append("- ").append(who);
                if (!when.isEmpty()) sb.append(" (").append(when).append(")");
                sb.append(": ").append(truncateSnippet(s.bodyMarkdown())).append('\n');
            }
            if (unreadCount > snippets.size()) {
                sb.append("... and ").append(unreadCount - snippets.size()).append(" more.\n");
            }
            sb.append('\n');
        }
        if (roomUrl != null) {
            sb.append("Open ").append(roomLabel).append(": ").append(roomUrl).append("\n\n");
        }
        sb.append(isChannel
                ? "You can adjust the delay or disable email notifications in Channel settings (or your Profile).\n"
                : "You can adjust the delay or disable email notifications in your Profile.\n");
        return sb.toString();
    }

    private static String buildHtml(String app, String roomLabel, long unreadCount, String unit,
                                    @Nullable List<Snippet> snippets, ZoneId zone,
                                    @Nullable String roomUrl, boolean isChannel) {
        var eApp = escapeHtml(app);
        var eRoom = escapeHtml(roomLabel);
        var sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><body style=\"font-family:system-ui,-apple-system,sans-serif;color:#1f2937;line-height:1.5;max-width:600px;margin:0 auto;padding:16px;\">");
        sb.append("<h2 style=\"margin:0 0 12px;font-size:18px;\">")
                .append(unreadCount).append(" unread ").append(escapeHtml(unit))
                .append(" in ").append(eRoom).append("</h2>");
        if (snippets != null && !snippets.isEmpty()) {
            sb.append("<ul style=\"list-style:none;padding:0;margin:0 0 16px;border-top:1px solid #e5e7eb;\">");
            for (var s : snippets) {
                var who = escapeHtml(authorLabel(s));
                var when = s.createdAt() != null
                        ? escapeHtml(SNIPPET_TIME.format(s.createdAt().atZone(zone)))
                        : "";
                var preview = escapeHtml(truncateSnippet(s.bodyMarkdown()));
                sb.append("<li style=\"padding:10px 0;border-bottom:1px solid #e5e7eb;\">")
                        .append("<div style=\"font-size:13px;color:#4b5563;margin-bottom:4px;\"><strong>")
                        .append(who).append("</strong>");
                if (!when.isEmpty()) {
                    sb.append(" &middot; ").append(when);
                }
                sb.append("</div><div style=\"font-size:14px;color:#111827;\">")
                        .append(preview).append("</div></li>");
            }
            sb.append("</ul>");
            if (unreadCount > snippets.size()) {
                sb.append("<p style=\"font-size:13px;color:#6b7280;margin:0 0 16px;\">&hellip; and ")
                        .append(unreadCount - snippets.size()).append(" more.</p>");
            }
        }
        if (roomUrl != null) {
            var eUrl = escapeHtml(roomUrl);
            sb.append("<p style=\"margin:0 0 20px;\"><a href=\"").append(eUrl)
                    .append("\" style=\"display:inline-block;padding:10px 16px;background:#2563eb;color:#ffffff;text-decoration:none;border-radius:6px;font-weight:600;\">Open ")
                    .append(eRoom).append("</a></p>");
        }
        sb.append("<p style=\"font-size:12px;color:#6b7280;margin:0;\">Sent by ").append(eApp)
                .append(isChannel
                        ? ". You can adjust the notification delay or disable email notifications in Channel settings or Profile.</p>"
                        : ". You can adjust the notification delay or disable email notifications in your Profile.</p>");
        sb.append("</body></html>");
        return sb.toString();
    }

    static String escapeHtml(String s) {
        if (s == null || s.isEmpty()) return "";
        var sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String authorLabel(Snippet s) {
        if (s.authorDisplayName() != null && !s.authorDisplayName().isBlank()) {
            return s.authorDisplayName().trim();
        }
        return s.authorUsername() != null ? "@" + s.authorUsername() : "Someone";
    }

    private static String replacePlaceholders(String template, String app, String channel,
                                              long count, String unit) {
        var matcher = PLACEHOLDER.matcher(template);
        var sb = new StringBuilder(template.length() + 32);
        while (matcher.find()) {
            var replacement = switch (matcher.group(1)) {
                case "app" -> app;
                case "channel" -> channel;
                case "count" -> Long.toString(count);
                case "unit" -> unit;
                default -> matcher.group(0);
            };
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String truncateSnippet(@Nullable String body) {
        if (body == null || body.isBlank()) return "(attachment)";
        var flat = WHITESPACE.matcher(body).replaceAll(" ").trim();
        if (flat.length() <= SNIPPET_MAX_CHARS) return flat;
        int end = SNIPPET_MAX_CHARS - 1;
        if (end > 0 && Character.isHighSurrogate(flat.charAt(end - 1))) {
            end--;
        }
        return flat.substring(0, end) + "…";
    }

    public static String sanitizeHeader(@Nullable String raw) {
        if (raw == null) return "";
        return HEADER_UNSAFE.matcher(raw).replaceAll(" ").trim();
    }

    static @Nullable String buildChannelUrl(@Nullable String baseUrl, Long channelId) {
        return buildRoomUrl(baseUrl, "/channels/", channelId);
    }

    static @Nullable String buildRoomUrl(@Nullable String baseUrl, String pathPrefix, @Nullable Long roomId) {
        if (baseUrl == null || baseUrl.isBlank() || roomId == null) return null;
        var trimmed = baseUrl.trim().replaceAll("/+$", "");
        if (HEADER_UNSAFE.matcher(trimmed).find() || WHITESPACE.matcher(trimmed).find()) {
            return null;
        }
        try {
            var uri = URI.create(trimmed);
            var scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return trimmed + pathPrefix + roomId;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
