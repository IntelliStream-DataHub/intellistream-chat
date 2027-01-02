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

package ai.intellistream.chat.repository;

import ai.intellistream.chat.domain.ChannelRead;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ChannelReadRepository extends CrudRepository<ChannelRead, Long> {

    Optional<ChannelRead> findByChannelIdAndUserId(Long channelId, Long userId);

    @Query("INSERT INTO channel_reads (channel_id, user_id, last_read_at) "
            + "VALUES (:channelId, :userId, :at) "
            + "ON CONFLICT (channel_id, user_id) DO UPDATE SET last_read_at = GREATEST(channel_reads.last_read_at, EXCLUDED.last_read_at)")
    void upsertLastRead(Long channelId, Long userId, Instant at);

    @Query("INSERT INTO channel_reads (channel_id, user_id, last_read_at) "
            + "SELECT DISTINCT msg.channel_id, CAST(:userId AS bigint), CAST(:now AS timestamptz) "
            + "FROM message_mentions mn "
            + "JOIN users viewer ON viewer.id = mn.user_id "
            + "JOIN messages msg ON msg.id = mn.message_id AND msg.tenant_id = viewer.tenant_id "
            + "LEFT JOIN channel_reads cr ON cr.channel_id = msg.channel_id AND cr.user_id = :userId "
            + "WHERE mn.user_id = :userId "
            + "AND msg.deleted_at IS NULL "
            + "AND (cr.last_read_at IS NULL OR msg.created_at > cr.last_read_at) "
            + "AND (EXISTS (SELECT 1 FROM channels ch WHERE ch.id = msg.channel_id AND ch.tenant_id = viewer.tenant_id AND ch.type = 'PUBLIC') "
            + "  OR EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = msg.channel_id AND cm.user_id = :userId)) "
            + "ON CONFLICT (channel_id, user_id) DO UPDATE SET last_read_at = GREATEST(channel_reads.last_read_at, EXCLUDED.last_read_at)")
    int markAllChannelsWithUnreadMentionsRead(Long userId, Instant now);
}
