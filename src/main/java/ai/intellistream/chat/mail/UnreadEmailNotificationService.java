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
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.service.AppSettingsService;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.PageRequest;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds users with overdue unread channel messages, formats a summary + recent snippet email,
 * delivers it via SMTP, and stamps {@code channel_members.last_email_notified_at} /
 * {@code last_email_message_at} on success.
 *
 * <p>Database reads and watermark stamps run in short primary-DB transactions (never holding a DB
 * connection open across outbound SMTP network I/O).
 */
@Service
public class UnreadEmailNotificationService {

    private static final Logger log = LoggerFactory.getLogger(UnreadEmailNotificationService.class);

    private final ChannelMemberRepository memberRepository;
    private final MessageRepository messageRepository;
    private final AppSettingsService appSettings;
    private final MailProperties properties;
    private final MailDelivery delivery;
    private final TransactionTemplate primaryTx;
    private final String defaultZone;

    public UnreadEmailNotificationService(ChannelMemberRepository memberRepository,
                                          MessageRepository messageRepository,
                                          AppSettingsService appSettings,
                                          MailProperties properties,
                                          MailDelivery delivery,
                                          PlatformTransactionManager txManager,
                                          @Value("${ichat.default-zone:}") String defaultZone) {
        this.memberRepository = memberRepository;
        this.messageRepository = messageRepository;
        this.appSettings = appSettings;
        this.properties = properties;
        this.delivery = delivery;
        this.primaryTx = new TransactionTemplate(txManager);
        this.defaultZone = defaultZone;
    }

    /**
     * Sweep once for due unread channel email notifications as of {@code now}.
     *
     * @return number of emails successfully sent in this sweep
     */
    public int sendDueNotifications(Instant now) {
        if (!properties.isEnabled() || !delivery.isAvailable()) {
            return 0;
        }
        var candidates = loadCandidates(now);
        if (candidates.isEmpty()) {
            return 0;
        }

        var settings = appSettings.current();
        var sanitizedApp = EmailNotificationFormatter.sanitizeHeader(settings != null ? settings.getTitle() : null);
        var appTitle = sanitizedApp.isEmpty() ? "IntelliStream Chat" : sanitizedApp;
        var sanitizedFromName = EmailNotificationFormatter.sanitizeHeader(properties.getFromName());
        var fromName = sanitizedFromName.isEmpty() ? appTitle : sanitizedFromName;

        int sent = 0;
        int processed = 0;
        for (var c : candidates) {
            processed++;
            var snippets = loadSnippets(c);
            if (snippets.isEmpty()) {
                // Messages were deleted, read, or membership/opt-out/archive changed concurrently; skip cleanly.
                continue;
            }
            var zone = resolveZone(c);
            var formatted = EmailNotificationFormatter.format(
                    properties.getSubject(),
                    appTitle,
                    c.channelId(),
                    c.channelName(),
                    c.unreadCount(),
                    c.mentionsOnly(),
                    snippets,
                    zone,
                    properties.getBaseUrl());
            boolean delivered = false;
            boolean stampRejected = false;
            try {
                delivery.send(
                        properties.getFrom(),
                        fromName,
                        c.userEmail(),
                        formatted.subject(),
                        formatted.textBody(),
                        formatted.htmlBody());
                delivered = true;
            } catch (AddressException | MailParseException | MailPreparationException badRecipient) {
                log.warn("Skipping unread email notification for user {} (channel {}): invalid recipient/message ({})",
                        c.userId(), c.channelId(), badRecipient.getMessage());
                // Advance watermark so an unsendable recipient never pins the head of the queue.
                stampRejected = true;
            } catch (MailAuthenticationException authEx) {
                log.error("SMTP authentication failed ({}); aborting remaining {} notification(s) in this sweep",
                        authEx.getMessage(), candidates.size() - processed);
                break;
            } catch (MailSendException sendEx) {
                if (isPerRecipientFailure(sendEx)) {
                    // Permanent 5xx per-recipient SMTP rejection (non-empty invalidAddresses):
                    // advance watermark so this row cannot starve valid recipients.
                    log.warn("Recipient permanently rejected by SMTP for user {} (channel {}): {}; continuing sweep",
                            c.userId(), c.channelId(), sendEx.getMessage());
                    stampRejected = true;
                } else {
                    log.warn("SMTP transport/sender failure for user {} (channel {}): {}; aborting remaining {} notification(s)",
                            c.userId(), c.channelId(), sendEx.getMessage(), candidates.size() - processed);
                    break;
                }
            } catch (MailException mailEx) {
                log.warn("SMTP delivery failed for user {} (channel {}): {}; aborting remaining {} notification(s)",
                        c.userId(), c.channelId(), mailEx.getMessage(), candidates.size() - processed);
                break;
            } catch (IllegalStateException configEx) {
                log.error("Mail delivery configuration error ({}); aborting remaining {} notification(s) in this sweep",
                        configEx.getMessage(), candidates.size() - processed);
                break;
            } catch (Exception ex) {
                log.warn("Could not send unread email notification for user {} (channel {})",
                        c.userId(), c.channelId(), ex);
                continue;
            }
            if (delivered || stampRejected) {
                try {
                    stampSent(c.memberId(), now, c.newestUnreadAt());
                    if (delivered) sent++;
                } catch (DataAccessException dbEx) {
                    if (delivered) sent++;
                    log.error("Failed to record email watermark for member {}; aborting remaining {} notification(s) to avoid duplicate sends",
                            c.memberId(), candidates.size() - processed, dbEx);
                    break;
                }
            }
        }
        return sent;
    }

    /**
     * True when a {@link MailSendException} represents a permanent per-recipient SMTP rejection
     * (an {@link AddressException} or a {@link SendFailedException} carrying non-empty
     * {@link SendFailedException#getInvalidAddresses()}) rather than a sender/account/relay
     * rejection ({@code SMTPSenderFailedException}), transient 4xx/552 deferral
     * ({@code validUnsentAddresses} with empty {@code invalidAddresses}), or transport outage.
     */
    static boolean isPerRecipientFailure(MailSendException ex) {
        if (containsSenderFailure(ex.getCause())) {
            return false;
        }
        if (ex.getFailedMessages() != null && !ex.getFailedMessages().isEmpty()) {
            for (var err : ex.getFailedMessages().values()) {
                if (containsSenderFailure(err)) return false;
            }
            for (var err : ex.getFailedMessages().values()) {
                if (containsPerRecipientCause(err)) return true;
            }
        }
        return containsPerRecipientCause(ex.getCause());
    }

    private static boolean containsSenderFailure(Throwable t) {
        for (var cur = t; cur != null; cur = cur.getCause()) {
            if ("SMTPSenderFailedException".equals(cur.getClass().getSimpleName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsPerRecipientCause(Throwable t) {
        for (var cur = t; cur != null; cur = cur.getCause()) {
            if ("SMTPSenderFailedException".equals(cur.getClass().getSimpleName())) {
                return false;
            }
            if (cur instanceof AddressException) return true;
            if (cur instanceof SendFailedException sfe) {
                var invalid = sfe.getInvalidAddresses();
                if (invalid != null && invalid.length > 0) return true;
                var validUnsent = sfe.getValidUnsentAddresses();
                if (validUnsent != null && validUnsent.length > 0) {
                    // Transient 4xx / 552 RCPT TO deferral (e.g. greylisting or AWS SES 454 throttling):
                    // never stamp or treat as permanent per-recipient rejection.
                    return false;
                }
            }
        }
        return false;
    }

    private List<Candidate> loadCandidates(Instant now) {
        var lookbackCutoff = now.minus(Duration.ofHours(properties.getMaxLookbackHours()));
        return primaryTx.execute(status -> {
            var rows = memberRepository.findDueEmailNotifications(
                    now,
                    lookbackCutoff,
                    properties.getDefaultUnreadDelayMinutes(),
                    properties.getDefaultRepeatDelayMinutes(),
                    properties.getBatchSize());
            var out = new ArrayList<Candidate>(rows.size());
            for (var r : rows) {
                out.add(new Candidate(
                        ((Number) r[0]).longValue(),
                        ((Number) r[1]).longValue(),
                        (String) r[2],
                        ((Number) r[3]).longValue(),
                        (String) r[4],
                        (String) r[5],
                        (String) r[6],
                        (String) r[7],
                        "MENTIONS".equals(String.valueOf(r[8])),
                        toInstant(r[9]),
                        ((Number) r[10]).longValue(),
                        toInstant(r[11]),
                        toInstant(r[12])));
            }
            return out;
        });
    }

    private List<EmailNotificationFormatter.Snippet> loadSnippets(Candidate c) {
        return primaryTx.execute(status -> {
            var page = PageRequest.of(0, properties.getMaxSnippets());
            var rows = c.mentionsOnly()
                    ? messageRepository.findUnreadMentionSnippetsForEmail(
                            c.channelId(), c.userId(), c.watermark(), c.newestUnreadAt(), page)
                    : messageRepository.findUnreadSnippetsForEmail(
                            c.channelId(), c.userId(), c.watermark(), c.newestUnreadAt(), page);
            if (rows.isEmpty()) return List.of();
            var ordered = new ArrayList<EmailNotificationFormatter.Snippet>(rows.size());
            for (var m : rows) {
                ordered.add(new EmailNotificationFormatter.Snippet(
                        m.getAuthor().getDisplayName(),
                        m.getAuthor().getUsername(),
                        m.getBodyMarkdown(),
                        m.getCreatedAt()));
            }
            Collections.reverse(ordered); // chronological oldest-to-newest inside the email
            return ordered;
        });
    }

    private void stampSent(Long memberId, Instant notifiedAt, Instant newestMessageAt) {
        primaryTx.executeWithoutResult(status ->
                memberRepository.stampEmailNotified(memberId, notifiedAt, newestMessageAt));
    }

    private ZoneId resolveZone(Candidate c) {
        for (var candidateZone : new String[]{c.zoneId(), c.detectedZoneId(), c.oidcZoneId()}) {
            if (candidateZone != null && !candidateZone.isBlank()) {
                try {
                    return ZoneId.of(candidateZone.trim());
                } catch (Exception ignored) {
                    // fall through to next tier
                }
            }
        }
        return User.zoneOrSystemDefault(defaultZone);
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Instant i) return i;
        if (value instanceof Timestamp ts) return ts.toInstant();
        if (value instanceof OffsetDateTime odt) return odt.toInstant();
        throw new IllegalStateException("Unexpected timestamp value from Postgres: " + value);
    }

    record Candidate(
            Long memberId,
            Long channelId,
            String channelName,
            Long userId,
            String userEmail,
            String zoneId,
            String detectedZoneId,
            String oidcZoneId,
            boolean mentionsOnly,
            Instant watermark,
            long unreadCount,
            Instant oldestUnreadAt,
            Instant newestUnreadAt) {}
}
