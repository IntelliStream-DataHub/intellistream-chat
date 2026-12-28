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

package ai.intellistream.chat.web.dto;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.NotificationLevel;
import io.micronaut.serde.annotation.Serdeable;

import java.util.Comparator;
import java.util.Locale;

@Serdeable
public record ChannelSidebarDto(
        Long id,
        String slug,
        String name,
        ChannelType type,
        boolean joined,
        boolean favourite,
        long unreadCount,
        long mentionCount,
        NotificationLevel notifyLevel
) {
    public static final Comparator<ChannelSidebarDto> BY_NAME = Comparator
            .comparing((ChannelSidebarDto d) -> d.name().toLowerCase(Locale.ROOT))
            .thenComparing(ChannelSidebarDto::id);

    public static ChannelSidebarDto notJoined(Channel c) {
        return new ChannelSidebarDto(c.id(), c.slug(), c.name(), c.type(),
                false, false, 0L, 0L, NotificationLevel.DEFAULT);
    }

    public static ChannelSidebarDto joined(Channel c, ChannelMember membership) {
        var level = membership.notifyLevel();
        return new ChannelSidebarDto(c.id(), c.slug(), c.name(), c.type(),
                true, membership.favourite(), 0L, 0L,
                level == null ? NotificationLevel.DEFAULT : level);
    }

    public ChannelSidebarDto withCounts(long unread, long mentions) {
        return new ChannelSidebarDto(id, slug, name, type, joined, favourite, unread, mentions, notifyLevel);
    }

    public enum UnreadCue { NONE, BOLD, COUNT }

    public NotificationLevel effectiveNotifyLevel(NotificationLevel accountDefault) {
        return notifyLevel.resolvedAgainst(accountDefault);
    }

    public boolean muted(NotificationLevel accountDefault) {
        return effectiveNotifyLevel(accountDefault) == NotificationLevel.NONE;
    }

    public UnreadCue unreadCue(NotificationLevel accountDefault) {
        if (mentionCount > 0) return UnreadCue.COUNT;
        if (unreadCount <= 0 || muted(accountDefault)) return UnreadCue.NONE;
        return UnreadCue.BOLD;
    }
}
