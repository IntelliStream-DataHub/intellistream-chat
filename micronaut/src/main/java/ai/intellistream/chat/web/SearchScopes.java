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
import ai.intellistream.chat.service.SearchService.ScopeKind;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

public final class SearchScopes {

    public static final String ACCESSIBLE = "accessible";
    public static final String CHANNEL = "channel";
    public static final String CONVERSATION = "conversation";
    public static final String EVERYWHERE = "all";

    private SearchScopes() {}

    public static ScopeKind resolve(@Nullable String requested, @Nullable Channel channel,
                                    @Nullable Conversation conversation) {
        if (requested != null && !requested.isBlank()) {
            return switch (requested.toLowerCase(Locale.ROOT)) {
                case CHANNEL -> channel == null ? ScopeKind.ACCESSIBLE : ScopeKind.CHANNEL;
                case CONVERSATION -> conversation == null ? ScopeKind.ACCESSIBLE : ScopeKind.CONVERSATION;
                case EVERYWHERE -> ScopeKind.EVERYWHERE;
                default -> ScopeKind.ACCESSIBLE;
            };
        }
        if (channel != null) return ScopeKind.CHANNEL;
        if (conversation != null) return ScopeKind.CONVERSATION;
        return ScopeKind.ACCESSIBLE;
    }

    public static String wireName(ScopeKind kind) {
        return switch (kind) {
            case CHANNEL -> CHANNEL;
            case CONVERSATION -> CONVERSATION;
            case EVERYWHERE -> EVERYWHERE;
            case ACCESSIBLE -> ACCESSIBLE;
        };
    }
}
