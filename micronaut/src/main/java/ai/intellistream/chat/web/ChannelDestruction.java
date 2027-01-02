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
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.web.dto.ChannelEvent;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Shared destroy -> broadcast -> revoke orchestrator for channel destruction.
 */
@Singleton
public class ChannelDestruction {

    private final ChannelService channelService;
    private final WsHub wsHub;
    private final ChannelAlertPublisher channelAlerts;

    public ChannelDestruction(ChannelService channelService,
                              WsHub wsHub,
                              ChannelAlertPublisher channelAlerts) {
        this.channelService = channelService;
        this.wsHub = wsHub;
        this.channelAlerts = channelAlerts;
    }

    public void destroy(Channel channel, User me, boolean workspaceAdmin, @Nullable String confirmName) {
        if (!Objects.equals(channel.tenantId(), me.tenantId())) {
            throw new ResourceNotFoundException("Channel not found: " + channel.id());
        }
        channelService.requireCanDestroy(workspaceAdmin);
        if (!confirms(channel, confirmName)) {
            throw new PublicBadRequestException("Type the channel's name exactly to confirm deletion.");
        }
        long id = channel.id();
        long tenantId = me.tenantId();
        var members = channelAlerts.snapshotMemberIds(id);
        channelService.destroy(channel, me, workspaceAdmin);
        var event = ChannelEvent.deleted(id);
        wsHub.broadcast("/topic/channels/" + id, event);
        channelAlerts.alertChannelEvent(tenantId, id, event, members);
        channelService.revokeAllSubscriptions(id);
    }

    static boolean confirms(Channel channel, @Nullable String confirmName) {
        return confirmName != null
                && confirmName.trim().equalsIgnoreCase(channel.name().trim());
    }
}
