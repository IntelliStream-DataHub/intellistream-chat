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
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * The web layer's two verbs for link previews, so every controller says the same thing.
 *
 * <p>{@link #decorate} is for reads: given DTOs about to be returned or rendered, attach the card
 * each one already has (one query for the list). {@link #unfurl} is for writes: once a message is
 * durable and broadcast, ask for its card and, when it arrives, publish a {@code link-preview}
 * event on the room's topic. A create broadcast is <em>not</em> decorated — the hot path stays
 * query-free — because the event that follows fills the card in whether it was cached or fetched.
 *
 * <p>Both are no-ops when {@code ichat.link-previews.enabled=false}.
 */
@Component
public class LinkPreviews {

    private final LinkPreviewService service;
    private final SimpMessagingTemplate broker;

    public LinkPreviews(LinkPreviewService service, SimpMessagingTemplate broker) {
        this.service = service;
        this.broker = broker;
    }

    /**
     * The card for one body, or null. A fetched preview when there is one; otherwise a bare play
     * button when the body's first link is a video, so the player never depends on the unfurl —
     * a fetch that failed, or previews turned off entirely, must not take it away.
     */
    private static LinkPreviewDto orVideoForUrl(LinkPreviewDto fetched, String url) {
        if (fetched != null) return fetched;
        return url == null ? null : LinkPreviewDto.videoOnly(url);
    }

    public List<MessageDto> decorate(List<MessageDto> messages) {
        if (messages.isEmpty()) return messages;
        var urls = new ArrayList<String>(messages.size());
        boolean anyUrl = false;
        for (var m : messages) {
            var u = LinkUrls.firstPreviewable(m.bodyMarkdown()).orElse(null);
            urls.add(u);
            if (u != null) anyUrl = true;
        }
        if (!anyUrl) return messages;
        var previews = service.isEnabled() ? service.previewsForUrls(urls) : null;
        var out = new ArrayList<MessageDto>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            var m = messages.get(i);
            var p = orVideoForUrl(previews == null ? null : previews.get(i), urls.get(i));
            out.add(p == null ? m : m.withLinkPreview(p));
        }
        return out;
    }

    public MessageDto decorate(MessageDto message) {
        var url = LinkUrls.firstPreviewable(message.bodyMarkdown()).orElse(null);
        if (url == null) return message;
        var p = orVideoForUrl(service.isEnabled() ? service.previewsForUrls(List.of(url)).getFirst() : null, url);
        return p == null ? message : message.withLinkPreview(p);
    }

    public List<ConversationMessageDto> decorateConversation(List<ConversationMessageDto> messages) {
        if (messages.isEmpty()) return messages;
        var urls = new ArrayList<String>(messages.size());
        boolean anyUrl = false;
        for (var m : messages) {
            var u = LinkUrls.firstPreviewable(m.bodyMarkdown()).orElse(null);
            urls.add(u);
            if (u != null) anyUrl = true;
        }
        if (!anyUrl) return messages;
        var previews = service.isEnabled() ? service.previewsForUrls(urls) : null;
        var out = new ArrayList<ConversationMessageDto>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            var m = messages.get(i);
            var p = orVideoForUrl(previews == null ? null : previews.get(i), urls.get(i));
            out.add(p == null ? m : m.withLinkPreview(p));
        }
        return out;
    }

    public ConversationMessageDto decorate(ConversationMessageDto message) {
        var url = LinkUrls.firstPreviewable(message.bodyMarkdown()).orElse(null);
        if (url == null) return message;
        var p = orVideoForUrl(service.isEnabled() ? service.previewsForUrls(List.of(url)).getFirst() : null, url);
        return p == null ? message : message.withLinkPreview(p);
    }

    /** After a channel message is durable and broadcast. Returns at once. */
    public void unfurl(MessageDto message) {
        service.request(message.bodyMarkdown(), preview -> broker.convertAndSend(
                "/topic/channels/" + message.channelId(),
                MessageEvent.linkPreview(message.id(), message.channelId(), preview)));
    }

    /** After a conversation message is durable and broadcast. Returns at once. */
    public void unfurl(ConversationMessageDto message) {
        service.request(message.bodyMarkdown(), preview -> broker.convertAndSend(
                "/topic/conversations/" + message.conversationId(),
                ConversationEvent.linkPreview(message.conversationId(), message.id(), preview)));
    }
}
