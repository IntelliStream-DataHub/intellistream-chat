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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.ChannelFileRow;
import ai.intellistream.chat.web.dto.ChannelFileDto;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

@Singleton
public class ChannelFileService {

    public static final int PAGE_SIZE = 50;

    private final AttachmentRepository attachments;
    private final ChannelService channels;

    public ChannelFileService(AttachmentRepository attachments, ChannelService channels) {
        this.attachments = attachments;
        this.channels = channels;
    }

    @Serdeable
    public record ChannelFilePage(List<ChannelFileDto> files, long total,
                                  int page, int pageSize, boolean hasMore) {}

    @ReadOnly
    public ChannelFilePage list(Channel channel, User viewer, @Nullable String query, int page) {
        channels.requireMember(channel, viewer);
        var pattern = UserFileService.likePattern(query);
        int safePage = Math.max(0, page);
        long offset = (long) safePage * PAGE_SIZE;
        long total = attachments.countLiveInChannel(channel.id(), pattern);
        if (offset >= total) {
            return new ChannelFilePage(List.of(), total, safePage, PAGE_SIZE, false);
        }
        var rows = attachments.findLiveInChannel(channel.id(), pattern, PAGE_SIZE, offset);
        return new ChannelFilePage(toDtos(channel, rows), total, safePage, PAGE_SIZE,
                offset + PAGE_SIZE < total);
    }

    private static List<ChannelFileDto> toDtos(Channel channel, List<ChannelFileRow> rows) {
        var out = new ArrayList<ChannelFileDto>(rows.size());
        for (var r : rows) {
            var anchorId = r.parentId() == null ? r.messageId() : r.parentId();
            boolean hasAvatar = r.uploaderAvatarKey() != null && !r.uploaderAvatarKey().isBlank();
            long avatarVersion = r.uploaderAvatarUpdatedAt() == null ? 0L : r.uploaderAvatarUpdatedAt().toEpochMilli();
            out.add(new ChannelFileDto(
                    r.id(),
                    r.filename(),
                    r.contentType(),
                    r.sizeBytes(),
                    r.createdAt(),
                    "/api/attachments/" + r.id() + "/download",
                    "/channels/" + channel.id() + "?m=" + anchorId + "#m=" + anchorId,
                    r.uploaderUsername(),
                    r.uploaderDisplayName(),
                    hasAvatar,
                    avatarVersion));
        }
        return List.copyOf(out);
    }
}
