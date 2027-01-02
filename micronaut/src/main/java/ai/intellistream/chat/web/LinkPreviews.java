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

import ai.intellistream.chat.linkpreview.LinkPreviewService;
import ai.intellistream.chat.linkpreview.LinkUrls;
import ai.intellistream.chat.web.dto.ConversationEvent;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.LinkPreviewDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.ws.WsHub;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

@Singleton
public class LinkPreviews {

    private final LinkPreviewService service;
    private final WsHub wsHub;

    public LinkPreviews(LinkPreviewService service, WsHub wsHub) {
        this.service = service;
        this.wsHub = wsHub;
    }

    private static @Nullable LinkPreviewDto orVideoForUrl(@Nullable LinkPreviewDto fetched, @Nullable String url) {
        if (fetched != null) return fetched;
        return url == null ? null : LinkPreviewDto.videoOnly(url);
    }

    public List<MessageDto> decorate(long tenantId, List<MessageDto> messages) {
        if (messages.isEmpty()) return messages;
        var urls = new ArrayList<String>(messages.size());
        boolean anyUrl = false;
        for (var m : messages) {
            var u = LinkUrls.firstPreviewable(m.bodyMarkdown()).orElse(null);
            urls.add(u);
            if (u != null) anyUrl = true;
        }
        if (!anyUrl) return messages;
        var previews = service.isEnabled() ? service.previewsForUrls(tenantId, urls) : null;
        var out = new ArrayList<MessageDto>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            var m = messages.get(i);
            var p = orVideoForUrl(previews == null ? null : previews.get(i), urls.get(i));
            out.add(p == null ? m : m.withLinkPreview(p));
        }
        return out;
    }

    public MessageDto decorate(long tenantId, MessageDto message) {
        var url = LinkUrls.firstPreviewable(message.bodyMarkdown()).orElse(null);
        if (url == null) return message;
        var p = orVideoForUrl(service.isEnabled() ? service.previewsForUrls(tenantId, List.of(url)).getFirst() : null, url);
        return p == null ? message : message.withLinkPreview(p);
    }

    public List<ConversationMessageDto> decorateConversation(long tenantId, List<ConversationMessageDto> messages) {
        if (messages.isEmpty()) return messages;
        var urls = new ArrayList<String>(messages.size());
        boolean anyUrl = false;
        for (var m : messages) {
            var u = LinkUrls.firstPreviewable(m.bodyMarkdown()).orElse(null);
            urls.add(u);
            if (u != null) anyUrl = true;
        }
        if (!anyUrl) return messages;
        var previews = service.isEnabled() ? service.previewsForUrls(tenantId, urls) : null;
        var out = new ArrayList<ConversationMessageDto>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            var m = messages.get(i);
            var p = orVideoForUrl(previews == null ? null : previews.get(i), urls.get(i));
            out.add(p == null ? m : m.withLinkPreview(p));
        }
        return out;
    }

    public ConversationMessageDto decorate(long tenantId, ConversationMessageDto message) {
        var url = LinkUrls.firstPreviewable(message.bodyMarkdown()).orElse(null);
        if (url == null) return message;
        var p = orVideoForUrl(service.isEnabled() ? service.previewsForUrls(tenantId, List.of(url)).getFirst() : null, url);
        return p == null ? message : message.withLinkPreview(p);
    }

    public void unfurl(long tenantId, MessageDto message) {
        service.request(tenantId, message.bodyMarkdown(), preview -> wsHub.broadcast(
                "/topic/channels/" + message.channelId(),
                MessageEvent.linkPreview(message.id(), message.channelId(), preview)));
    }

    public void unfurl(long tenantId, ConversationMessageDto message) {
        service.request(tenantId, message.bodyMarkdown(), preview -> wsHub.broadcast(
                "/topic/conversations/" + message.conversationId(),
                ConversationEvent.linkPreview(message.conversationId(), message.id(), preview)));
    }
}
