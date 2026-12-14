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
import ai.intellistream.chat.domain.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;


public interface ChannelMemberRepository extends JpaRepository<ChannelMember, Long> {

    Optional<ChannelMember> findByChannelAndUser(Channel channel, User user);

    /** Lock a channel's rows of a given role (SELECT … FOR UPDATE) so concurrent role changes on
     *  the channel serialize — used by demote to enforce the last-admin invariant race-free. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from ChannelMember m join fetch m.user where m.channel = :channel and m.role = :role")
    List<ChannelMember> findByChannelAndRoleForUpdate(Channel channel, ChannelRole role);

    @Query("""
            select m from ChannelMember m
            join fetch m.user
            where m.channel = :channel
            order by m.joinedAt asc
            """)
    List<ChannelMember> findAllByChannelOrderByJoinedAtAsc(Channel channel);

    List<ChannelMember> findAllByUser(User user);

    /**
     * The channel's other members, longest-standing first — page it to 1 to get the successor when
     * the last admin leaves.
     *
     * <p>Longest-standing rather than, say, most active: it needs no extra data, it is stable, and
     * it is explicable to the person it happens to ("you were here first"). The {@code id} tiebreak
     * matters because {@code joined_at} defaults to {@code now()} and everyone bulk-invited in one
     * statement shares a timestamp.
     */
    @Query("""
            select m from ChannelMember m
            join fetch m.user
            where m.channel = :channel and m.user <> :excluding
            order by m.joinedAt asc, m.id asc
            """)
    List<ChannelMember> findOthersOldestFirst(Channel channel, User excluding, Pageable pageable);

    /** Memberships with their channels eager-fetched — the sidebar render reads m.getChannel()
     *  per row, so the plain findAllByUser lazy-loaded one channel per membership (N28). */
    @Query("select m from ChannelMember m join fetch m.channel where m.user = :user")
    List<ChannelMember> findAllByUserFetchingChannel(User user);

    /**
     * The same, minus archived channels — what the sidebar renders.
     *
     * <p>A separate query rather than a filter over {@link #findAllByUserFetchingChannel}, because
     * the two callers want different sets and the difference is not cosmetic. The sidebar is "the
     * channels you are working in", and an archived one is by definition not one of those; the
     * membership is deliberately kept (unarchiving restores the row to the sidebar with its
     * favourite and notification settings intact, and its read marker where it was), it is only
     * hidden. The other caller annotates search results with whether the viewer has joined, and
     * there "you are a member" is true whatever the channel's state.
     *
     * <p>Filtered in the query, not after it: the sidebar's follow-up unread and mention counts are
     * driven off this list, and counting unread in channels the user cannot see or post to is work
     * done to produce a number nothing renders.
     */
    @Query("""
            select m from ChannelMember m
            join fetch m.channel c
            where m.user = :user and c.archivedAt is null
            """)
    List<ChannelMember> findLiveByUserFetchingChannel(User user);

    @Query("""
            select m.channel from ChannelMember m
            where m.user = :user
            order by m.channel.name asc
            """)
    List<Channel> findChannelsForUser(User user);

    /** Index-only id projection for search ACL, saved-items filtering, and browse directory. */
    @Query("select m.channel.id from ChannelMember m where m.user = :user")
    List<Long> findChannelIdsForUser(@Param("user") User user);

    boolean existsByUserAndRole(User user, ChannelRole role);

    boolean existsByChannelAndUser(Channel channel, User user);

    /** Of the given user ids, which are members of {@code channel} — used to keep private-channel
     *  mentions from reaching non-members (N2), in one query rather than N membership checks. */
    @Query("select m.user.id from ChannelMember m where m.channel = :channel and m.user.id in :userIds")
    List<Long> findMemberUserIds(Channel channel, java.util.Collection<Long> userIds);

    /** Member usernames for a channel — used by ChannelAlertPublisher's 60s cached fan-out. */
    @Query("select m.user.username from ChannelMember m where m.channel.id = :channelId")
    List<String> findUsernamesByChannelId(@Param("channelId") Long channelId);

    long countByChannel(Channel channel);

    /** Member counts grouped by channel id, for the admin summary table. */
    @Query("select m.channel.id, count(m) from ChannelMember m group by m.channel.id")
    List<Object[]> countMembersPerChannel();

    /** Insert a MEMBER row if absent, ignore if the (channel,user) row already exists (N1). */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @org.springframework.data.jpa.repository.Query(value = "insert into channel_members (channel_id, user_id, role) values (:channelId, :userId, 'MEMBER') on conflict (channel_id, user_id) do nothing", nativeQuery = true)
    void insertMemberIgnore(@org.springframework.data.repository.query.Param("channelId") Long channelId, @org.springframework.data.repository.query.Param("userId") Long userId);

    /**
     * Find channel memberships with qualifying unread messages whose unread wait delay (and, when
     * still unread since a previous email, repeat cooldown window) have both elapsed.
     *
     * <p>Columns in order: {@code member_id, channel_id, channel_name, user_id, user_email,
     * zone_id, detected_zone_id, oidc_zone_id, effective_level, watermark, unread_count,
     * oldest_unread_at, newest_unread_at}.
     */
    @Query(value = """
            with active_channels as (
                select distinct m.channel_id
                  from messages m
                 where m.deleted_at is null
                   and m.created_at > cast(:lookbackCutoff as timestamptz)
            ),
            eligible as (
                select cm.id as member_id,
                       c.id as channel_id,
                       c.name as channel_name,
                       u.id as user_id,
                       btrim(u.email) as user_email,
                       u.zone_id as zone_id,
                       u.detected_zone_id as detected_zone_id,
                       u.oidc_zone_id as oidc_zone_id,
                       case when cm.notify_level = 'DEFAULT' then u.notify_default else cm.notify_level end as effective_level,
                       greatest(
                           coalesce(cr.last_read_at, '-infinity'::timestamptz),
                           cm.joined_at,
                           coalesce(cm.last_email_message_at, '-infinity'::timestamptz),
                           cast(:lookbackCutoff as timestamptz)
                       ) as watermark,
                       coalesce(cm.email_notify_delay_minutes, u.email_notify_delay_minutes, :defaultDelayMinutes) as eff_delay,
                       coalesce(cm.email_notify_repeat_minutes, u.email_notify_repeat_minutes, :defaultRepeatMinutes) as eff_repeat,
                       cm.last_email_notified_at as last_notified_at,
                       cr.last_read_at as last_read_at
                  from active_channels ac
                  join channel_members cm on cm.channel_id = ac.channel_id
                  join channels c on c.id = cm.channel_id
                  join users u on u.id = cm.user_id
                  left join channel_reads cr on cr.channel_id = cm.channel_id and cr.user_id = cm.user_id
                 where c.archived_at is null
                   and u.suspended_at is null
                   and u.email is not null
                   and btrim(u.email) <> ''
                   and (:requireVerifiedEmail = false or u.email_verified = true)
                   and coalesce(cm.email_notify_enabled, u.email_notify_enabled) = true
                   and (case when cm.notify_level = 'DEFAULT' then u.notify_default else cm.notify_level end) <> 'NONE'
            )
            select e.member_id,
                   e.channel_id,
                   e.channel_name,
                   e.user_id,
                   e.user_email,
                   e.zone_id,
                   e.detected_zone_id,
                   e.oidc_zone_id,
                   e.effective_level,
                   e.watermark,
                   count(m.id) as unread_count,
                   min(m.created_at) as oldest_unread_at,
                   max(m.created_at) as newest_unread_at
              from eligible e
              join messages m on m.channel_id = e.channel_id
             where m.deleted_at is null
               and m.author_id <> e.user_id
               and m.created_at > e.watermark
               and (
                   e.effective_level = 'ALL'
                   or (e.effective_level = 'MENTIONS' and exists (
                       select 1 from message_mentions mn
                        where mn.message_id = m.id and mn.user_id = e.user_id
                   ))
               )
               and (
                   e.last_notified_at is null
                   or (e.last_read_at is not null and e.last_read_at >= e.last_notified_at)
                   or e.last_notified_at <= cast(:now as timestamptz) - make_interval(mins => e.eff_repeat)
               )
             group by e.member_id, e.channel_id, e.channel_name, e.user_id, e.user_email,
                      e.zone_id, e.detected_zone_id, e.oidc_zone_id, e.effective_level,
                      e.watermark, e.eff_delay
            having min(m.created_at) <= cast(:now as timestamptz) - make_interval(mins => e.eff_delay)
             order by min(m.created_at) asc
             limit :batchSize
            """, nativeQuery = true)
    List<Object[]> findDueEmailNotifications(@Param("now") java.time.Instant now,
                                             @Param("lookbackCutoff") java.time.Instant lookbackCutoff,
                                             @Param("defaultDelayMinutes") int defaultDelayMinutes,
                                             @Param("defaultRepeatMinutes") int defaultRepeatMinutes,
                                             @Param("batchSize") int batchSize,
                                             @Param("requireVerifiedEmail") boolean requireVerifiedEmail);

    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ChannelMember cm
               set cm.lastEmailNotifiedAt = case
                       when cm.lastEmailNotifiedAt is null or cm.lastEmailNotifiedAt < :notifiedAt
                       then :notifiedAt else cm.lastEmailNotifiedAt end,
                   cm.lastEmailMessageAt = case
                       when cm.lastEmailMessageAt is null or cm.lastEmailMessageAt < :newestMessageAt
                       then :newestMessageAt else cm.lastEmailMessageAt end
             where cm.id = :memberId
            """)
    int stampEmailNotified(@Param("memberId") Long memberId,
                           @Param("notifiedAt") java.time.Instant notifiedAt,
                           @Param("newestMessageAt") java.time.Instant newestMessageAt);

    /**
     * Seed watermark on inheriting memberships when a user re-enables email globally so stale
     * backlog from while disabled is not retroactively emailed, without swallowing pending unread
     * messages on channels explicitly pinned to enabled.
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ChannelMember cm
               set cm.lastEmailMessageAt = :at
             where cm.user.id = :userId
               and cm.emailNotifyEnabled is null
               and (cm.lastEmailMessageAt is null or cm.lastEmailMessageAt < :at)
            """)
    int seedEmailWatermarkForUser(@Param("userId") Long userId,
                                  @Param("at") java.time.Instant at);
}
