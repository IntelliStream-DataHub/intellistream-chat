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

import ai.intellistream.chat.domain.AppSettings;
import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.service.AppSettingsService;
import jakarta.mail.Address;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UnreadEmailNotificationServiceTest {

    private ChannelMemberRepository memberRepo;
    private MessageRepository messageRepo;
    private AppSettingsService appSettings;
    private MailProperties props;
    private MailDelivery delivery;
    private UnreadEmailNotificationService service;

    @BeforeEach
    void setUp() {
        memberRepo = mock(ChannelMemberRepository.class);
        messageRepo = mock(MessageRepository.class);
        appSettings = mock(AppSettingsService.class);
        props = new MailProperties();
        props.setEnabled(true);
        props.setHost("smtp.example.com");
        props.setFrom("no-reply@example.com");
        props.setBaseUrl("https://chat.example.com");
        delivery = mock(MailDelivery.class);
        when(delivery.isAvailable()).thenReturn(true);
        when(appSettings.current()).thenReturn(new AppSettings());

        var txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
        service = new UnreadEmailNotificationService(
                memberRepo, messageRepo, appSettings, props, delivery, txManager, "UTC");
    }

    private static Object[] candidateRow(long memberId, long channelId, String channelName,
                                         long userId, String email, String level,
                                         Instant watermark, long count, Instant oldest, Instant newest) {
        return new Object[]{
                memberId, channelId, channelName, userId, email,
                "Europe/Oslo", null, null, level, watermark, count, oldest, newest
        };
    }

    private static Message sampleMessage(String authorUsername, String body) {
        var author = new User("kc-" + authorUsername, authorUsername, authorUsername + "@example.com", authorUsername);
        var channel = new Channel("general", "General", null, ChannelType.PUBLIC, author);
        return new Message(channel, author, body);
    }

    @Test
    void sendsEmailAndStampsWatermarkOnSuccess() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var watermark = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");
        var newest = Instant.parse("2026-12-09T11:40:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.<Object[]>of(candidateRow(10L, 42L, "general", 7L, "bob@example.com",
                        "ALL", watermark, 2L, oldest, newest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), eq(7L), eq(watermark), eq(newest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "Are you there?")));

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isEqualTo(1);
        verify(delivery).send(
                eq("no-reply@example.com"),
                eq("IntelliStream Chat"),
                eq("bob@example.com"),
                eq("[IntelliStream Chat] 2 unread in #general"),
                anyString(),
                anyString());
        verify(memberRepo).stampEmailNotified(10L, now, newest);
    }

    @Test
    void abortsRemainingSweepAndDoesNotStampOnAuthFailure() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "hello")));
        doThrow(new MailAuthenticationException("bad creds"))
                .when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isZero();
        verify(delivery, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        verify(memberRepo, never()).stampEmailNotified(any(), any(), any());
    }

    @Test
    void skipsBadRecipientAddressStampsWatermarkAndContinuesSweep() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "not-an-email", "MENTIONS", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "MENTIONS", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadMentionSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "hi @carol")));
        doThrow(new AddressException("bad address"))
                .when(delivery).send(anyString(), anyString(), eq("not-an-email"), anyString(), anyString(), anyString());

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isEqualTo(1);
        // Watermark stamped on bad recipient so it cannot pin the head of the queue.
        verify(memberRepo, times(1)).stampEmailNotified(10L, now, oldest);
        verify(memberRepo, times(1)).stampEmailNotified(11L, now, oldest);
    }

    @Test
    void perRecipientSmtpRejectionStampsAndContinuesWithoutStarvingOtherUsers() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "suppressed@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "update")));

        var sfe = new SendFailedException(
                "554 Message rejected: Email address is not verified",
                null,
                new Address[0],
                new Address[0],
                new Address[]{new InternetAddress("suppressed@example.com")});
        var perRecipient = new MailSendException(Map.of("msg", sfe));
        doThrow(perRecipient)
                .when(delivery).send(anyString(), anyString(), eq("suppressed@example.com"),
                        anyString(), anyString(), anyString());

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isEqualTo(1);
        verify(memberRepo).stampEmailNotified(10L, now, oldest);
        verify(memberRepo).stampEmailNotified(11L, now, oldest);
    }

    @Test
    void transportLevelMailSendExceptionAbortsSweepWithoutStamping() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "update")));
        doThrow(new MailSendException("Connection timed out"))
                .when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isZero();
        verify(delivery, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        verify(memberRepo, never()).stampEmailNotified(any(), any(), any());
    }

    /** Subclass matching Angus/Jakarta Mail's SMTPSenderFailedException simple class name. */
    private static final class SMTPSenderFailedException extends SendFailedException {
        SMTPSenderFailedException(String msg, Address[] invalid) {
            super(msg, null, new Address[0], new Address[0], invalid);
        }
    }

    /** Subclass matching Angus/Jakarta Mail's SMTPAddressFailedException simple class name. */
    private static final class SMTPAddressFailedException extends SendFailedException {
        SMTPAddressFailedException(String msg) {
            super(msg);
        }
    }

    @Test
    void transient4xxRcptToWithChainedSmtpAddressFailedAbortsWithoutStamping() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "update")));

        // Angus Mail puts 4xx/552 RCPT TO failures into validUnsent with empty invalidAddresses,
        // while chaining SMTPAddressFailedException as nextException / cause.
        var chained = new SMTPAddressFailedException("454 Throttling failure: Maximum sending rate exceeded");
        var transientRcpt = new SendFailedException(
                "Invalid Addresses",
                chained,
                new Address[0],
                new Address[]{new InternetAddress("bob@example.com")},
                new Address[0]);
        doThrow(new MailSendException(Map.of("msg", transientRcpt)))
                .when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isZero();
        verify(delivery, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        verify(memberRepo, never()).stampEmailNotified(any(), any(), any());
    }

    @Test
    void configurationIllegalStateAbortsSweepImmediately() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "update")));
        doThrow(new IllegalStateException("Invalid configured ichat.mail.from address"))
                .when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        assertThat(service.sendDueNotifications(now)).isZero();
        verify(delivery, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        verify(memberRepo, never()).stampEmailNotified(any(), any(), any());
    }

    @Test
    void accountOrSender554RejectionAbortsSweepWithoutStamping() throws Exception {
        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "update")));

        // AWS SES account-level 554 (empty invalidAddresses) must NOT be treated as per-recipient.
        var paused = new SendFailedException("554 Account sending paused");
        doThrow(new MailSendException(Map.of("msg", paused)))
                .when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        int sent = service.sendDueNotifications(now);

        assertThat(sent).isZero();
        verify(delivery, times(1)).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        verify(memberRepo, never()).stampEmailNotified(any(), any(), any());

        // SMTPSenderFailedException must never be treated as per-recipient even if invalidAddresses is set.
        var senderFailed = new SMTPSenderFailedException(
                "550 MAIL FROM rejected", new Address[]{new InternetAddress("no-reply@example.com")});
        assertThat(UnreadEmailNotificationService.isPerRecipientFailure(
                new MailSendException(Map.of("msg", senderFailed)))).isFalse();
    }

    @Test
    void noOpWhenMailIsDisabled() {
        props.setEnabled(false);

        assertThat(service.sendDueNotifications(Instant.now())).isZero();
        verify(memberRepo, never()).findDueEmailNotifications(any(), any(), anyInt(), anyInt(), anyInt());
    }
}
