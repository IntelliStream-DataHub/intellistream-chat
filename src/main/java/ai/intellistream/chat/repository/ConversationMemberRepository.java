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

import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;


public interface ConversationMemberRepository extends JpaRepository<ConversationMember, Long> {

    Optional<ConversationMember> findByConversationAndUser(Conversation conversation, User user);

    /** Same lookup but eager-fetching the member's user, so the caller can build a DTO after the
     *  transaction closes (open-in-view is off) — used by addToGroup's return (N1). */
    @Query("select m from ConversationMember m join fetch m.user where m.conversation = :conversation and m.user = :user")
    Optional<ConversationMember> findByConversationAndUserFetchingUser(Conversation conversation, User user);

    boolean existsByConversationAndUser(Conversation conversation, User user);

    @Query("""
            select m from ConversationMember m
            join fetch m.user
            where m.conversation = :conversation
            order by m.joinedAt asc
            """)
    List<ConversationMember> findAllByConversationOrderByJoinedAtAsc(Conversation conversation);

    @Query("""
            select m.conversation from ConversationMember m
            where m.user = :user
            order by m.joinedAt desc
            """)
    List<Conversation> findConversationsForUser(User user);

    /**
     * Just the ids — this is the search ACL, read fresh on every query so a membership change
     * takes effect immediately. Ids only (not {@link #findConversationsForUser}) because the
     * search path needs nothing but the filter terms, and a user with thousands of group
     * conversations should not hydrate thousands of entities to run one query.
     */
    @Query("select m.conversation.id from ConversationMember m where m.user = :user")
    List<Long> findConversationIdsForUser(User user);

    /**
     * For each conversation in {@code convIds}, count messages newer than the viewer's
     * last_read_at marker (treated as "all unread" when null) and authored by someone else.
     * Returns rows of {@code [conversationId, count]}; conversations with zero unread are
     * absent from the result.
     *
     * <p>"Authored by someone else" has one exception: a conversation the viewer is the only member
     * of. In a DM with yourself every message is your own, so the ordinary rule counts nothing and
     * the badge can never light — which is fine for notes you typed and wrong for the one thing that
     * writes there without you: a fired {@code /remind me}. A reminder that arrives while you are
     * looking elsewhere has to leave a mark, so in a one-member conversation your own messages do
     * count. Multi-member behaviour is untouched: your own messages are still not unread to you.
     */
    @Query(value = """
            select msg.conversation_id, count(*)
              from conversation_messages msg
              join conversation_members cmem
                   on cmem.conversation_id = msg.conversation_id and cmem.user_id = :userId
              join (select conversation_id, count(*) as member_count
                      from conversation_members
                     where conversation_id in (:convIds)
                     group by conversation_id) mc
                   on mc.conversation_id = msg.conversation_id
             where msg.conversation_id in (:convIds)
               and (msg.author_id <> :userId or mc.member_count = 1)
               and msg.created_at > coalesce(cmem.last_read_at, '-infinity'::timestamptz)
             group by msg.conversation_id
            """, nativeQuery = true)
    List<Object[]> countUnreadPerConversation(@Param("userId") Long userId,
                                              @Param("convIds") Collection<Long> convIds);

    /** Batch counterpart users for DIRECT conversations — avoids N+1 members() queries on sidebar load. */
    @Query("""
            select cm.conversation.id, u
            from ConversationMember cm
            join cm.user u
            where cm.conversation.id in :conversationIds and u.id <> :excludeUserId
            """)
    List<Object[]> findCounterpartUsers(
            @Param("conversationIds") Collection<Long> conversationIds,
            @Param("excludeUserId") Long excludeUserId);

    /**
     * The other participants of the given conversations — rows of
     * {@code [conversationId, username, displayName]}, excluding {@code excludeUserId}.
     *
     * <p>The file manager needs a name for the place each DM file was posted, and a DIRECT
     * conversation has no title: it is identified by whoever is on the other end. One query for the
     * whole page rather than a lookup per row.
     */
    @Query("""
            select cm.conversation.id, u.username, u.displayName
            from ConversationMember cm
            join cm.user u
            where cm.conversation.id in :conversationIds and u.id <> :excludeUserId
            """)
    List<Object[]> findCounterparts(
            @org.springframework.data.repository.query.Param("conversationIds") Collection<Long> conversationIds,
            @org.springframework.data.repository.query.Param("excludeUserId") Long excludeUserId);

    /**
     * The viewer's raw notification level in every conversation they belong to, as
     * {@code [conversationId, level]} rows.
     *
     * <p>One query for the whole sidebar rather than a lookup per row, and raw rather than resolved
     * for the same reason the channel sidebar carries a raw level: the row resolves it against the
     * account default in the template, so a user changing that default moves every un-overridden
     * row without anything being recomputed per conversation.
     */
    @Query("select m.conversation.id, m.notifyLevel from ConversationMember m where m.user = :user")
    List<Object[]> findNotifyLevelsForUser(@Param("user") User user);

    /** Insert a membership if absent, ignore on the (conversation,user) conflict (N1). */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @org.springframework.data.jpa.repository.Query(value = "insert into conversation_members (conversation_id, user_id) values (:conversationId, :userId) on conflict (conversation_id, user_id) do nothing", nativeQuery = true)
    void insertMemberIgnore(@org.springframework.data.repository.query.Param("conversationId") Long conversationId, @org.springframework.data.repository.query.Param("userId") Long userId);

    /**
     * Find self-direct conversations ("You") with overdue unread messages (e.g. from an AI agent
     * notifying the owner via MCP or a fired {@code /remind me}) that qualify for an unread-email
     * notification as of {@code now}.
     *
     * <p>Honours the user's account email toggle, delay and repeat cooldown, mute setting
     * ({@code notify_level <> 'NONE'}), suspension flag, and lookback cutoff — mirroring
     * {@code ChannelMemberRepository.findDueEmailNotifications}.
     */
    @Query(value = """
            with active_self_convs as (
                select distinct msg.conversation_id
                  from conversation_messages msg
                 where msg.created_at > cast(:lookbackCutoff as timestamptz)
            ),
            eligible as (
                select cm.id as member_id,
                       c.id as conversation_id,
                       u.id as user_id,
                       btrim(u.email) as user_email,
                       u.zone_id as zone_id,
                       u.detected_zone_id as detected_zone_id,
                       u.oidc_zone_id as oidc_zone_id,
                       greatest(
                           coalesce(cm.last_read_at, '-infinity'::timestamptz),
                           coalesce(cm.last_email_message_at, '-infinity'::timestamptz),
                           cast(:lookbackCutoff as timestamptz)
                       ) as watermark,
                       coalesce(u.email_notify_delay_minutes, :defaultDelayMinutes) as eff_delay,
                       coalesce(u.email_notify_repeat_minutes, :defaultRepeatMinutes) as eff_repeat,
                       cm.last_email_notified_at as last_notified_at,
                       cm.last_read_at as last_read_at
                  from active_self_convs ac
                  join conversations c on c.id = ac.conversation_id
                  join conversation_members cm on cm.conversation_id = c.id
                  join users u on u.id = cm.user_id
                 where c.type = 'DIRECT'
                   and c.dm_key = cast(u.id as text) || ':' || cast(u.id as text)
                   and u.suspended_at is null
                   and u.email is not null
                   and btrim(u.email) <> ''
                   and (:requireVerifiedEmail = false or u.email_verified = true)
                   and u.email_notify_enabled = true
                   and (case when cm.notify_level = 'DEFAULT' then u.notify_dm_default else cm.notify_level end) <> 'NONE'
            )
            select e.member_id,
                   e.conversation_id,
                   e.user_id,
                   e.user_email,
                   e.zone_id,
                   e.detected_zone_id,
                   e.oidc_zone_id,
                   e.watermark,
                   count(msg.id) as unread_count,
                   min(msg.created_at) as oldest_unread_at,
                   max(msg.created_at) as newest_unread_at
              from eligible e
              join conversation_messages msg on msg.conversation_id = e.conversation_id
             where msg.created_at > e.watermark
               and (
                   e.last_notified_at is null
                   or (e.last_read_at is not null and e.last_read_at >= e.last_notified_at)
                   or e.last_notified_at <= cast(:now as timestamptz) - make_interval(mins => e.eff_repeat)
               )
             group by e.member_id, e.conversation_id, e.user_id, e.user_email,
                      e.zone_id, e.detected_zone_id, e.oidc_zone_id,
                      e.watermark, e.eff_delay
            having min(msg.created_at) <= cast(:now as timestamptz) - make_interval(mins => e.eff_delay)
             order by min(msg.created_at) asc
             limit :batchSize
            """, nativeQuery = true)
    List<Object[]> findDueSelfDmEmailNotifications(@Param("now") java.time.Instant now,
                                                   @Param("lookbackCutoff") java.time.Instant lookbackCutoff,
                                                   @Param("defaultDelayMinutes") int defaultDelayMinutes,
                                                   @Param("defaultRepeatMinutes") int defaultRepeatMinutes,
                                                   @Param("batchSize") int batchSize,
                                                   @Param("requireVerifiedEmail") boolean requireVerifiedEmail);

    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ConversationMember cm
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
     * Seed watermark on all conversation memberships for {@code userId} when the user re-enables
     * email globally so stale self-DM backlog from while disabled is not retroactively emailed.
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ConversationMember cm
               set cm.lastEmailMessageAt = :at
             where cm.user.id = :userId
               and (cm.lastEmailMessageAt is null or cm.lastEmailMessageAt < :at)
            """)
    int seedEmailWatermarkForUser(@Param("userId") Long userId,
                                  @Param("at") java.time.Instant at);
}
