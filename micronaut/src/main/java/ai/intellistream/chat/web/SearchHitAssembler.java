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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.ConversationRepository;
import ai.intellistream.chat.search.MessageIndexService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.SearchHitDto;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Singleton
public class SearchHitAssembler {

    private static final int SNIPPET_LENGTH = 200;

    private final SearchService searchService;
    private final MarkdownRenderer markdown;
    private final MessageIndexService messageIndex;
    private final UserService userService;
    private final ChannelRepository channelRepository;
    private final ConversationRepository conversationRepository;

    public SearchHitAssembler(SearchService searchService,
                              MarkdownRenderer markdown,
                              MessageIndexService messageIndex,
                              UserService userService,
                              ChannelRepository channelRepository,
                              ConversationRepository conversationRepository) {
        this.searchService = searchService;
        this.markdown = markdown;
        this.messageIndex = messageIndex;
        this.userService = userService;
        this.channelRepository = channelRepository;
        this.conversationRepository = conversationRepository;
    }

    public List<SearchHitDto> assemble(User viewer, List<SearchService.SearchHit> hits, @Nullable String rawQuery) {
        if (hits.isEmpty()) return List.of();
        var query = SearchService.highlightableBody(rawQuery);
        var highlighter = messageIndex.startHighlight(query);

        var authorIds = new HashSet<Long>();
        var channelIds = new HashSet<Long>();
        var convIds = new HashSet<Long>();
        var bodies = new ArrayList<String>(hits.size());
        for (var hit : hits) {
            switch (hit) {
                case SearchService.SearchHit.ChannelHit c -> {
                    authorIds.add(c.message().authorId());
                    channelIds.add(c.message().channelId());
                    bodies.add(c.message().bodyMarkdown());
                }
                case SearchService.SearchHit.ConversationHit c -> {
                    authorIds.add(c.message().authorId());
                    convIds.add(c.message().conversationId());
                    bodies.add(c.message().bodyMarkdown());
                }
            }
        }
        long tenantId = viewer.tenantId();
        Map<Long, User> authors = userService.findByIdMapInTenant(tenantId, authorIds);
        Map<Long, Channel> channels = channelIds.isEmpty() ? Map.of()
                : channelRepository.findByTenantIdAndIdIn(tenantId, channelIds).stream()
                        .collect(Collectors.toMap(Channel::id, Function.identity()));
        Map<Long, Conversation> conversations = convIds.isEmpty() ? Map.of()
                : conversationRepository.findByTenantIdAndIdIn(tenantId, convIds).stream()
                        .collect(Collectors.toMap(Conversation::id, Function.identity()));

        var labels = searchService.conversationLabels(viewer, conversations.values());
        var filenames = searchService.attachmentFilenames(hits);
        var knownMentions = markdown.resolveMentionUsernames(tenantId, bodies);

        var out = new ArrayList<SearchHitDto>(hits.size());
        for (var hit : hits) {
            switch (hit) {
                case SearchService.SearchHit.ChannelHit c -> {
                    var author = authors.get(c.message().authorId());
                    var channel = channels.get(c.message().channelId());
                    if (author == null || channel == null) continue;
                    out.add(SearchHitDto.ofChannel(
                            c.message(), channel, author, c.joined(),
                            markdown.render(c.message().bodyMarkdown(), knownMentions),
                            highlighter.highlightBody(c.message().bodyMarkdown(), SNIPPET_LENGTH),
                            matchedFilenames(highlighter, query, filenames.of(hit))));
                }
                case SearchService.SearchHit.ConversationHit c -> {
                    var author = authors.get(c.message().authorId());
                    var conv = conversations.get(c.message().conversationId());
                    if (author == null || conv == null) continue;
                    out.add(SearchHitDto.ofConversation(
                            c.message(), conv, author,
                            labels.get(conv.id()),
                            markdown.renderInConversation(c.message().bodyMarkdown(), knownMentions),
                            highlighter.highlightBody(c.message().bodyMarkdown(), SNIPPET_LENGTH),
                            matchedFilenames(highlighter, query, filenames.of(hit))));
                }
            }
        }
        return List.copyOf(out);
    }

    private List<String> matchedFilenames(MessageIndexService.HighlightSession highlighter,
                                          String query, List<String> filenames) {
        if (filenames.isEmpty() || query.isBlank()) return List.of();
        var matched = new ArrayList<String>(filenames.size());
        for (var filename : filenames) {
            var highlighted = highlighter.highlightFilename(filename);
            if (highlighted != null) matched.add(highlighted);
        }
        return List.copyOf(matched);
    }
}
