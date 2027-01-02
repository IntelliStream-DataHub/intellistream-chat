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

package ai.intellistream.chat.mail;

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.service.AppSettingsService;
import io.micronaut.context.annotation.Value;
import io.micronaut.data.exceptions.DataAccessException;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds users with overdue unread channel or self-DM messages, formats digest emails, delivers
 * via SMTP outside DB transactions, and stamps notification watermarks on success.
 */
@Singleton
public class UnreadEmailNotificationService {

    private static final Logger log = LoggerFactory.getLogger(UnreadEmailNotificationService.class);

    private static final String CHANNEL_CANDIDATES_SQL = """
            with active_channels as (
                select distinct m.channel_id
                  from messages m
                 where m.deleted_at is null
                   and m.created_at > cast(? as timestamptz)
            ),
            eligible as (
                select cm.id as member_id,
                       c.tenant_id as tenant_id,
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
                           cast(? as timestamptz)
                       ) as watermark,
                       coalesce(cm.email_notify_delay_minutes, u.email_notify_delay_minutes, ?) as eff_delay,
                       coalesce(cm.email_notify_repeat_minutes, u.email_notify_repeat_minutes, ?) as eff_repeat,
                       cm.last_email_notified_at as last_notified_at,
                       cr.last_read_at as last_read_at
                  from active_channels ac
                  join channel_members cm on cm.channel_id = ac.channel_id
                  join channels c on c.id = cm.channel_id
                  join tenants t on t.id = c.tenant_id
                  join users u on u.id = cm.user_id
                  left join channel_reads cr on cr.channel_id = cm.channel_id and cr.user_id = cm.user_id
                 where t.active = true
                   and c.archived_at is null
                   and u.suspended_at is null
                   and u.email is not null
                   and btrim(u.email) <> ''
                   and (? = false or u.email_verified = true)
                   and coalesce(cm.email_notify_enabled, u.email_notify_enabled) = true
                   and (case when cm.notify_level = 'DEFAULT' then u.notify_default else cm.notify_level end) <> 'NONE'
            )
            select e.member_id,
                   e.tenant_id,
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
                   or e.last_notified_at <= cast(? as timestamptz) - make_interval(mins => e.eff_repeat)
               )
             group by e.member_id, e.tenant_id, e.channel_id, e.channel_name, e.user_id, e.user_email,
                      e.zone_id, e.detected_zone_id, e.oidc_zone_id, e.effective_level,
                      e.watermark, e.eff_delay
            having min(m.created_at) <= cast(? as timestamptz) - make_interval(mins => e.eff_delay)
             order by min(m.created_at) asc
             limit ?
            """;

    private static final String CHANNEL_SNIPPETS_ALL_SQL = """
            select u.display_name, u.username, m.body_markdown, m.created_at
              from messages m
              join users u on u.id = m.author_id
             where m.channel_id = ?
               and m.deleted_at is null
               and m.author_id <> ?
               and m.created_at > ?
               and m.created_at <= ?
               and exists (
                   select 1 from channel_members cm
                   join channels c on c.id = cm.channel_id
                   join users ru on ru.id = cm.user_id
                  where cm.channel_id = ?
                    and cm.user_id = ?
                    and c.archived_at is null
                    and ru.suspended_at is null
                    and (? = false or ru.email_verified = true)
                    and coalesce(cm.email_notify_enabled, ru.email_notify_enabled) = true
               )
               and not exists (
                   select 1 from channel_reads cr
                  where cr.channel_id = ?
                    and cr.user_id = ?
                    and cr.last_read_at >= m.created_at
               )
             order by m.created_at desc, m.id desc
             limit ?
            """;

    private static final String CHANNEL_SNIPPETS_MENTIONS_SQL = """
            select u.display_name, u.username, m.body_markdown, m.created_at
              from messages m
              join users u on u.id = m.author_id
             where m.channel_id = ?
               and m.deleted_at is null
               and m.author_id <> ?
               and m.created_at > ?
               and m.created_at <= ?
               and exists (
                   select 1 from channel_members cm
                   join channels c on c.id = cm.channel_id
                   join users ru on ru.id = cm.user_id
                  where cm.channel_id = ?
                    and cm.user_id = ?
                    and c.archived_at is null
                    and ru.suspended_at is null
                    and (? = false or ru.email_verified = true)
                    and coalesce(cm.email_notify_enabled, ru.email_notify_enabled) = true
               )
               and not exists (
                   select 1 from channel_reads cr
                  where cr.channel_id = ?
                    and cr.user_id = ?
                    and cr.last_read_at >= m.created_at
               )
               and exists (
                   select 1 from message_mentions mn
                  where mn.message_id = m.id and mn.user_id = ?
               )
             order by m.created_at desc, m.id desc
             limit ?
            """;

    private static final String SELF_DM_CANDIDATES_SQL = """
            with active_self_convs as (
                select distinct msg.conversation_id
                  from conversation_messages msg
                 where msg.created_at > cast(? as timestamptz)
            ),
            eligible as (
                select cm.id as member_id,
                       c.tenant_id as tenant_id,
                       c.id as conversation_id,
                       u.id as user_id,
                       btrim(u.email) as user_email,
                       u.zone_id as zone_id,
                       u.detected_zone_id as detected_zone_id,
                       u.oidc_zone_id as oidc_zone_id,
                       greatest(
                           coalesce(cm.last_read_at, '-infinity'::timestamptz),
                           coalesce(cm.last_email_message_at, '-infinity'::timestamptz),
                           cast(? as timestamptz)
                       ) as watermark,
                       coalesce(u.email_notify_delay_minutes, ?) as eff_delay,
                       coalesce(u.email_notify_repeat_minutes, ?) as eff_repeat,
                       cm.last_email_notified_at as last_notified_at,
                       cm.last_read_at as last_read_at
                  from active_self_convs ac
                  join conversations c on c.id = ac.conversation_id
                  join tenants t on t.id = c.tenant_id
                  join conversation_members cm on cm.conversation_id = c.id
                  join users u on u.id = cm.user_id
                 where t.active = true
                   and c.type = 'DIRECT'
                   and c.dm_key = cast(u.id as text) || ':' || cast(u.id as text)
                   and u.suspended_at is null
                   and u.email is not null
                   and btrim(u.email) <> ''
                   and (? = false or u.email_verified = true)
                   and u.email_notify_enabled = true
                   and (case when cm.notify_level = 'DEFAULT' then u.notify_dm_default else cm.notify_level end) <> 'NONE'
            )
            select e.member_id,
                   e.tenant_id,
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
                   or e.last_notified_at <= cast(? as timestamptz) - make_interval(mins => e.eff_repeat)
               )
             group by e.member_id, e.tenant_id, e.conversation_id, e.user_id, e.user_email,
                      e.zone_id, e.detected_zone_id, e.oidc_zone_id,
                      e.watermark, e.eff_delay
            having min(msg.created_at) <= cast(? as timestamptz) - make_interval(mins => e.eff_delay)
             order by min(msg.created_at) asc
             limit ?
            """;

    private static final String SELF_DM_SNIPPETS_SQL = """
            select u.display_name, u.username, m.body_markdown, m.created_at
              from conversation_messages m
              join users u on u.id = m.author_id
             where m.conversation_id = ?
               and m.created_at > ?
               and m.created_at <= ?
               and exists (
                   select 1 from conversation_members cm
                   join users ru on ru.id = cm.user_id
                  where cm.conversation_id = ?
                    and cm.user_id = ?
                    and ru.suspended_at is null
                    and ru.email_notify_enabled = true
                    and (? = false or ru.email_verified = true)
                    and (case when cm.notify_level = 'DEFAULT' then ru.notify_dm_default else cm.notify_level end) <> 'NONE'
                    and (cm.last_read_at is null or cm.last_read_at < m.created_at)
               )
             order by m.created_at desc, m.id desc
             limit ?
            """;

    private final ChannelMemberRepository memberRepository;
    private final ConversationMemberRepository conversationMemberRepository;
    private final JdbcOperations jdbc;
    private final AppSettingsService appSettings;
    private final MailProperties properties;
    private final MailDelivery delivery;
    private final SynchronousTransactionManager<Connection> txManager;
    private final String defaultZone;

    public UnreadEmailNotificationService(ChannelMemberRepository memberRepository,
                                          ConversationMemberRepository conversationMemberRepository,
                                          JdbcOperations jdbc,
                                          AppSettingsService appSettings,
                                          MailProperties properties,
                                          MailDelivery delivery,
                                          SynchronousTransactionManager<Connection> txManager,
                                          @Value("${ichat.default-zone:}") String defaultZone) {
        this.memberRepository = memberRepository;
        this.conversationMemberRepository = conversationMemberRepository;
        this.jdbc = jdbc;
        this.appSettings = appSettings;
        this.properties = properties;
        this.delivery = delivery;
        this.txManager = txManager;
        this.defaultZone = defaultZone;
    }

    public int sendDueNotifications(Instant now) {
        if (!properties.isEnabled() || !delivery.isAvailable()) {
            return 0;
        }
        var channelCandidates = loadCandidates(now);
        var selfDmCandidates = loadSelfDmCandidates(now, properties.getBatchSize());
        if (channelCandidates.isEmpty() && selfDmCandidates.isEmpty()) {
            return 0;
        }

        var queue = new ArrayList<WorkItem>(channelCandidates.size() + selfDmCandidates.size());
        for (var c : channelCandidates) queue.add(new ChannelItem(c));
        for (var c : selfDmCandidates) queue.add(new SelfDmItem(c));
        queue.sort(Comparator.comparing(WorkItem::oldestUnreadAt));
        int batchLimit = Math.min(queue.size(), properties.getBatchSize());

        var sanitizedFromName = EmailNotificationFormatter.sanitizeHeader(properties.getFromName());
        Map<Long, String> appTitleByTenant = new HashMap<>();

        int sent = 0;
        for (int i = 0; i < batchLimit; i++) {
            int remaining = batchLimit - (i + 1);
            var item = queue.get(i);
            if (item instanceof ChannelItem(var c)) {
                var snippets = loadSnippets(c);
                if (snippets.isEmpty()) continue;
                var appTitle = appTitleByTenant.computeIfAbsent(c.tenantId(), this::resolveAppTitle);
                var fromName = sanitizedFromName.isEmpty() ? appTitle : sanitizedFromName;
                var zone = resolveZone(c.zoneId(), c.detectedZoneId(), c.oidcZoneId());
                var formatted = EmailNotificationFormatter.format(
                        properties.getSubject(), appTitle, c.channelId(), c.channelName(),
                        c.unreadCount(), c.mentionsOnly(), snippets, zone, properties.getBaseUrl());
                var outcome = deliverOne(fromName, c.userEmail(), formatted,
                        "user " + c.userId() + " (channel " + c.channelId() + ")", remaining);
                if (outcome == DeliveryOutcome.ABORT) break;
                if (outcome == DeliveryOutcome.DELIVERED || outcome == DeliveryOutcome.STAMP_REJECTED) {
                    try {
                        stampSent(c.memberId(), now, c.newestUnreadAt());
                        if (outcome == DeliveryOutcome.DELIVERED) sent++;
                    } catch (DataAccessException dbEx) {
                        if (outcome == DeliveryOutcome.DELIVERED) sent++;
                        log.error("Failed to record email watermark for member {}; aborting remaining {}",
                                c.memberId(), remaining, dbEx);
                        break;
                    }
                }
            } else if (item instanceof SelfDmItem(var c)) {
                var snippets = loadSelfDmSnippets(c);
                if (snippets.isEmpty()) continue;
                var appTitle = appTitleByTenant.computeIfAbsent(c.tenantId(), this::resolveAppTitle);
                var fromName = sanitizedFromName.isEmpty() ? appTitle : sanitizedFromName;
                var zone = resolveZone(c.zoneId(), c.detectedZoneId(), c.oidcZoneId());
                var formatted = EmailNotificationFormatter.formatSelfDirectMessage(
                        properties.getSubject(), appTitle, c.conversationId(),
                        c.unreadCount(), snippets, zone, properties.getBaseUrl());
                var outcome = deliverOne(fromName, c.userEmail(), formatted,
                        "user " + c.userId() + " (self-DM " + c.conversationId() + ")", remaining);
                if (outcome == DeliveryOutcome.ABORT) break;
                if (outcome == DeliveryOutcome.DELIVERED || outcome == DeliveryOutcome.STAMP_REJECTED) {
                    try {
                        stampSelfDmSent(c.memberId(), now, c.newestUnreadAt());
                        if (outcome == DeliveryOutcome.DELIVERED) sent++;
                    } catch (DataAccessException dbEx) {
                        if (outcome == DeliveryOutcome.DELIVERED) sent++;
                        log.error("Failed to record self-DM email watermark for member {}; aborting remaining {}",
                                c.memberId(), remaining, dbEx);
                        break;
                    }
                }
            }
        }
        return sent;
    }

    private String resolveAppTitle(long tenantId) {
        var settings = appSettings.current(tenantId);
        var sanitizedApp = EmailNotificationFormatter.sanitizeHeader(settings != null ? settings.title() : null);
        return sanitizedApp.isEmpty() ? "IntelliStream Chat" : sanitizedApp;
    }

    private sealed interface WorkItem permits ChannelItem, SelfDmItem {
        Instant oldestUnreadAt();
    }

    private record ChannelItem(Candidate candidate) implements WorkItem {
        @Override public Instant oldestUnreadAt() { return candidate.oldestUnreadAt(); }
    }

    private record SelfDmItem(SelfDmCandidate candidate) implements WorkItem {
        @Override public Instant oldestUnreadAt() { return candidate.oldestUnreadAt(); }
    }

    private enum DeliveryOutcome { DELIVERED, STAMP_REJECTED, SKIP, ABORT }

    private DeliveryOutcome deliverOne(String fromName,
                                       String recipientEmail,
                                       EmailNotificationFormatter.FormattedEmail formatted,
                                       String targetLabel,
                                       int remaining) {
        try {
            delivery.send(properties.getFrom(), fromName, recipientEmail,
                    formatted.subject(), formatted.textBody(), formatted.htmlBody());
            return DeliveryOutcome.DELIVERED;
        } catch (AddressException badRecipient) {
            log.warn("Skipping unread email notification for {}: invalid recipient ({})",
                    targetLabel, badRecipient.getMessage());
            return DeliveryOutcome.STAMP_REJECTED;
        } catch (AuthenticationFailedException authEx) {
            log.error("SMTP authentication failed ({}); aborting remaining {} notification(s)",
                    authEx.getMessage(), remaining);
            return DeliveryOutcome.ABORT;
        } catch (SendFailedException sendEx) {
            if (isPerRecipientFailure(sendEx)) {
                log.warn("Recipient permanently rejected by SMTP for {}: {}; continuing sweep",
                        targetLabel, sendEx.getMessage());
                return DeliveryOutcome.STAMP_REJECTED;
            }
            log.warn("SMTP transport/sender failure for {}: {}; aborting remaining {}",
                    targetLabel, sendEx.getMessage(), remaining);
            return DeliveryOutcome.ABORT;
        } catch (MessagingException mailEx) {
            log.warn("SMTP delivery failed for {}: {}; aborting remaining {}",
                    targetLabel, mailEx.getMessage(), remaining);
            return DeliveryOutcome.ABORT;
        } catch (IllegalStateException configEx) {
            log.error("Mail delivery configuration error ({}); aborting remaining {}",
                    configEx.getMessage(), remaining);
            return DeliveryOutcome.ABORT;
        } catch (Exception ex) {
            log.warn("Could not send unread email notification for {}", targetLabel, ex);
            return DeliveryOutcome.SKIP;
        }
    }

    static boolean isPerRecipientFailure(Throwable ex) {
        for (var cur = ex; cur != null; cur = cur.getCause()) {
            if ("SMTPSenderFailedException".equals(cur.getClass().getSimpleName())) {
                return false;
            }
        }
        for (var cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof AddressException) return true;
            if (cur instanceof SendFailedException sfe) {
                var invalid = sfe.getInvalidAddresses();
                if (invalid != null && invalid.length > 0) return true;
                var validUnsent = sfe.getValidUnsentAddresses();
                if (validUnsent != null && validUnsent.length > 0) return false;
            }
        }
        return false;
    }

    private List<Candidate> loadCandidates(Instant now) {
        var lookback = now.minus(Duration.ofHours(properties.getMaxLookbackHours()));
        return txManager.executeWrite(status -> jdbc.prepareStatement(CHANNEL_CANDIDATES_SQL, ps -> {
            ps.setTimestamp(1, Timestamp.from(lookback));
            ps.setTimestamp(2, Timestamp.from(lookback));
            ps.setInt(3, properties.getDefaultUnreadDelayMinutes());
            ps.setInt(4, properties.getDefaultRepeatDelayMinutes());
            ps.setBoolean(5, properties.isRequireVerifiedEmail());
            ps.setTimestamp(6, Timestamp.from(now));
            ps.setTimestamp(7, Timestamp.from(now));
            ps.setInt(8, properties.getBatchSize());
            var out = new ArrayList<Candidate>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Candidate(
                            rs.getLong(1),
                            rs.getLong(2),
                            rs.getLong(3),
                            rs.getString(4),
                            rs.getLong(5),
                            rs.getString(6),
                            rs.getString(7),
                            rs.getString(8),
                            rs.getString(9),
                            "MENTIONS".equals(rs.getString(10)),
                            rs.getTimestamp(11).toInstant(),
                            rs.getLong(12),
                            rs.getTimestamp(13).toInstant(),
                            rs.getTimestamp(14).toInstant()));
                }
            }
            return out;
        }));
    }

    private List<EmailNotificationFormatter.Snippet> loadSnippets(Candidate c) {
        String sql = c.mentionsOnly() ? CHANNEL_SNIPPETS_MENTIONS_SQL : CHANNEL_SNIPPETS_ALL_SQL;
        return txManager.executeWrite(status -> jdbc.prepareStatement(sql, ps -> {
            ps.setLong(1, c.channelId());
            ps.setLong(2, c.userId());
            ps.setTimestamp(3, Timestamp.from(c.watermark()));
            ps.setTimestamp(4, Timestamp.from(c.newestUnreadAt()));
            ps.setLong(5, c.channelId());
            ps.setLong(6, c.userId());
            ps.setBoolean(7, properties.isRequireVerifiedEmail());
            ps.setLong(8, c.channelId());
            ps.setLong(9, c.userId());
            if (c.mentionsOnly()) {
                ps.setLong(10, c.userId());
                ps.setInt(11, properties.getMaxSnippets());
            } else {
                ps.setInt(10, properties.getMaxSnippets());
            }
            var out = new ArrayList<EmailNotificationFormatter.Snippet>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var ts = rs.getTimestamp(4);
                    out.add(new EmailNotificationFormatter.Snippet(
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            ts == null ? null : ts.toInstant()));
                }
            }
            Collections.reverse(out);
            return out;
        }));
    }

    private List<SelfDmCandidate> loadSelfDmCandidates(Instant now, int limit) {
        var lookback = now.minus(Duration.ofHours(properties.getMaxLookbackHours()));
        return txManager.executeWrite(status -> jdbc.prepareStatement(SELF_DM_CANDIDATES_SQL, ps -> {
            ps.setTimestamp(1, Timestamp.from(lookback));
            ps.setTimestamp(2, Timestamp.from(lookback));
            ps.setInt(3, properties.getDefaultUnreadDelayMinutes());
            ps.setInt(4, properties.getDefaultRepeatDelayMinutes());
            ps.setBoolean(5, properties.isRequireVerifiedEmail());
            ps.setTimestamp(6, Timestamp.from(now));
            ps.setTimestamp(7, Timestamp.from(now));
            ps.setInt(8, limit);
            var out = new ArrayList<SelfDmCandidate>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new SelfDmCandidate(
                            rs.getLong(1),
                            rs.getLong(2),
                            rs.getLong(3),
                            rs.getLong(4),
                            rs.getString(5),
                            rs.getString(6),
                            rs.getString(7),
                            rs.getString(8),
                            rs.getTimestamp(9).toInstant(),
                            rs.getLong(10),
                            rs.getTimestamp(11).toInstant(),
                            rs.getTimestamp(12).toInstant()));
                }
            }
            return out;
        }));
    }

    private List<EmailNotificationFormatter.Snippet> loadSelfDmSnippets(SelfDmCandidate c) {
        return txManager.executeWrite(status -> jdbc.prepareStatement(SELF_DM_SNIPPETS_SQL, ps -> {
            ps.setLong(1, c.conversationId());
            ps.setTimestamp(2, Timestamp.from(c.watermark()));
            ps.setTimestamp(3, Timestamp.from(c.newestUnreadAt()));
            ps.setLong(4, c.conversationId());
            ps.setLong(5, c.userId());
            ps.setBoolean(6, properties.isRequireVerifiedEmail());
            ps.setInt(7, properties.getMaxSnippets());
            var out = new ArrayList<EmailNotificationFormatter.Snippet>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var ts = rs.getTimestamp(4);
                    out.add(new EmailNotificationFormatter.Snippet(
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            ts == null ? null : ts.toInstant()));
                }
            }
            Collections.reverse(out);
            return out;
        }));
    }

    private void stampSent(Long memberId, Instant notifiedAt, Instant newestMessageAt) {
        txManager.executeWrite(status -> {
            memberRepository.stampEmailNotified(memberId, notifiedAt, newestMessageAt);
            return null;
        });
    }

    private void stampSelfDmSent(Long memberId, Instant notifiedAt, Instant newestMessageAt) {
        txManager.executeWrite(status -> {
            conversationMemberRepository.stampEmailNotified(memberId, notifiedAt, newestMessageAt);
            return null;
        });
    }

    private ZoneId resolveZone(@Nullable String zoneId, @Nullable String detectedZoneId, @Nullable String oidcZoneId) {
        for (var candidateZone : new String[]{zoneId, detectedZoneId, oidcZoneId}) {
            if (candidateZone != null && !candidateZone.isBlank()) {
                try {
                    return ZoneId.of(candidateZone.trim());
                } catch (DateTimeException ignored) {
                }
            }
        }
        return User.zoneOrSystemDefault(defaultZone);
    }

    record Candidate(
            Long memberId, long tenantId, Long channelId, String channelName, Long userId, String userEmail,
            @Nullable String zoneId, @Nullable String detectedZoneId, @Nullable String oidcZoneId,
            boolean mentionsOnly, Instant watermark, long unreadCount,
            Instant oldestUnreadAt, Instant newestUnreadAt) {}

    record SelfDmCandidate(
            Long memberId, long tenantId, Long conversationId, Long userId, String userEmail,
            @Nullable String zoneId, @Nullable String detectedZoneId, @Nullable String oidcZoneId,
            Instant watermark, long unreadCount, Instant oldestUnreadAt, Instant newestUnreadAt) {}
}
