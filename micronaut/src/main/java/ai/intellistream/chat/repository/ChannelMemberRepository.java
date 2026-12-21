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

import ai.intellistream.chat.domain.ChannelMember;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ChannelMemberRepository extends CrudRepository<ChannelMember, Long> {

    Optional<ChannelMember> findByChannelIdAndUserId(Long channelId, Long userId);

    boolean existsByChannelIdAndUserId(Long channelId, Long userId);

    List<ChannelMember> findByChannelIdOrderByJoinedAtAsc(Long channelId);

    List<ChannelMember> findByUserId(Long userId);

    long countByChannelId(Long channelId);

    @Query("SELECT u.username FROM channel_members cm JOIN users u ON u.id = cm.user_id "
            + "WHERE cm.channel_id = :channelId")
    List<String> findMemberUsernamesByChannelId(Long channelId);

    @Query("SELECT cm.user_id FROM channel_members cm WHERE cm.channel_id = :channelId")
    List<Long> findUserIdsByChannelId(Long channelId);

    @Query("SELECT cm.user_id, u.username FROM channel_members cm "
            + "JOIN users u ON u.id = cm.user_id "
            + "WHERE cm.channel_id = :channelId "
            + "AND u.suspended_at IS NULL "
            + "AND (CASE WHEN cm.notify_level = 'DEFAULT' THEN u.notify_default ELSE cm.notify_level END) <> 'NONE'")
    List<UnmutedMemberRow> findUnmutedMembersByChannelId(Long channelId);

    void deleteByChannelIdAndUserId(Long channelId, Long userId);
}
