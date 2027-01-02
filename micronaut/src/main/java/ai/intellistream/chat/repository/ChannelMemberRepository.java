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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.NotificationLevel;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ChannelMemberRepository extends CrudRepository<ChannelMember, Long> {

    Optional<ChannelMember> findByChannelIdAndUserId(Long channelId, Long userId);

    boolean existsByChannelIdAndUserId(Long channelId, Long userId);

    boolean existsByUserIdAndRole(Long userId, ChannelRole role);

    List<ChannelMember> findByChannelIdOrderByJoinedAtAsc(Long channelId);

    List<ChannelMember> findByUserId(Long userId);

    long countByChannelId(Long channelId);

    @Query("INSERT INTO channel_members (tenant_id, channel_id, user_id, role, joined_at, notify_level, favourite) "
            + "VALUES (:tenantId, :channelId, :userId, 'MEMBER', :joinedAt, 'DEFAULT', FALSE) "
            + "ON CONFLICT (channel_id, user_id) DO NOTHING")
    void insertMemberIgnore(Long tenantId, Long channelId, Long userId, Instant joinedAt);

    @Query("SELECT * FROM channel_members WHERE channel_id = :channelId AND role = :role ORDER BY id FOR UPDATE")
    List<ChannelMember> findByChannelIdAndRoleForUpdate(Long channelId, ChannelRole role);

    @Query("SELECT * FROM channel_members WHERE channel_id = :channelId AND user_id <> :excludeUserId "
            + "ORDER BY joined_at ASC, id ASC LIMIT :limit")
    List<ChannelMember> findOthersOldestFirst(Long channelId, Long excludeUserId, int limit);

    @Query("UPDATE channel_members SET role = :role WHERE id = :id")
    long updateRole(Long id, ChannelRole role);

    @Query("UPDATE channel_members SET favourite = :favourite WHERE id = :id")
    long updateFavourite(Long id, boolean favourite);

    @Query("UPDATE channel_members SET notify_level = :level WHERE id = :id")
    long updateNotifyLevel(Long id, NotificationLevel level);

    @Query("UPDATE channel_members SET email_notify_enabled = :enabled, "
            + "email_notify_delay_minutes = :delayMinutes, email_notify_repeat_minutes = :repeatMinutes "
            + "WHERE id = :id")
    long updateEmailNotify(Long id, @Nullable Boolean enabled,
                           @Nullable Integer delayMinutes, @Nullable Integer repeatMinutes);

    @Query("UPDATE channel_members SET last_email_message_at = :watermark WHERE id = :id")
    long advanceEmailMessageWatermark(Long id, Instant watermark);

    @Query("UPDATE channel_members SET last_email_message_at = GREATEST(COALESCE(last_email_message_at, '-infinity'::timestamptz), :watermark) "
            + "WHERE user_id = :userId")
    long seedEmailWatermarkForUser(Long userId, Instant watermark);

    @Query("SELECT c.* FROM channel_members cm JOIN channels c ON c.id = cm.channel_id "
            + "WHERE cm.user_id = :userId ORDER BY lower(c.name) ASC, c.id ASC")
    List<Channel> findChannelsForUser(Long userId);

    @Query("SELECT cm.* FROM channel_members cm JOIN channels c ON c.id = cm.channel_id "
            + "WHERE cm.user_id = :userId AND c.archived_at IS NULL")
    List<ChannelMember> findLiveMembershipsForUser(Long userId);

    @Query("SELECT cm.channel_id FROM channel_members cm WHERE cm.user_id = :userId")
    List<Long> findChannelIdsForUser(Long userId);

    @Query("SELECT cm.user_id FROM channel_members cm WHERE cm.channel_id = :channelId AND cm.user_id IN (:userIds)")
    List<Long> findMemberUserIdsAmong(Long channelId, Collection<Long> userIds);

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

    @Query("SELECT channel_id AS id, COUNT(*) AS cnt FROM channel_members WHERE tenant_id = :tenantId GROUP BY channel_id")
    List<IdCountRow> countMembersPerChannel(Long tenantId);

    @Query("UPDATE channel_members SET "
            + "last_email_notified_at = CASE WHEN last_email_notified_at IS NULL OR last_email_notified_at < :notifiedAt THEN :notifiedAt ELSE last_email_notified_at END, "
            + "last_email_message_at = CASE WHEN last_email_message_at IS NULL OR last_email_message_at < :newestMessageAt THEN :newestMessageAt ELSE last_email_message_at END "
            + "WHERE id = :memberId")
    long stampEmailNotified(Long memberId, Instant notifiedAt, Instant newestMessageAt);

    void deleteByChannelIdAndUserId(Long channelId, Long userId);
}
