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

import ai.intellistream.chat.domain.NotificationLevel;
import io.micronaut.serde.annotation.Serdeable;

import java.util.List;

@Serdeable
public record SidebarView(
        List<ChannelSidebarDto> channels,
        List<ChannelBrowseDto> suggestions,
        NotificationLevel notifyDefault,
        NotificationLevel notifyDmDefault
) {
    public boolean isEmpty() {
        return channels.isEmpty();
    }

    public List<ChannelSidebarDto> favourites() {
        return channels.stream().filter(ChannelSidebarDto::favourite).toList();
    }

    public List<ChannelSidebarDto> unstarred() {
        return channels.stream().filter(c -> !c.favourite()).toList();
    }

    public String channelIds() {
        var out = new StringBuilder();
        for (var c : channels) {
            if (out.length() > 0) out.append(',');
            out.append(c.id());
        }
        return out.toString();
    }
}
