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
import static org.mockito.ArgumentMatchers.anyBoolean;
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.<Object[]>of(candidateRow(10L, 42L, "general", 7L, "bob@example.com",
                        "ALL", watermark, 2L, oldest, newest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), eq(7L), eq(watermark), eq(newest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "not-an-email", "MENTIONS", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "MENTIONS", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadMentionSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "suppressed@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, oldest, oldest),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), any(), eq(wm), eq(oldest), eq(true), any(Pageable.class)))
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
        verify(memberRepo, never()).findDueEmailNotifications(any(), any(), anyInt(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void mergesChannelAndSelfDmByOldestUnreadWithoutStarvationAndHandlesSelfDmErrors() throws Exception {
        var convMemberRepo = mock(ai.intellistream.chat.repository.ConversationMemberRepository.class);
        var convMsgRepo = mock(ai.intellistream.chat.repository.ConversationMessageRepository.class);
        var bf = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        bf.addBean("convMembers", convMemberRepo);
        bf.addBean("convMessages", convMsgRepo);
        var txManager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
        props.setBatchSize(2);
        var merged = new UnreadEmailNotificationService(
                memberRepo, messageRepo,
                bf.getBeanProvider(ai.intellistream.chat.repository.ConversationMemberRepository.class),
                bf.getBeanProvider(ai.intellistream.chat.repository.ConversationMessageRepository.class),
                appSettings, props, delivery, txManager, "UTC");

        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T10:00:00Z");
        var tOldest = Instant.parse("2026-12-09T11:00:00Z"); // self-DM is oldest
        var tMid = Instant.parse("2026-12-09T11:10:00Z");    // channel 1
        var tNewest = Instant.parse("2026-12-09T11:20:00Z"); // channel 2 (should be cut by batchSize=2)

        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 2, true))
                .thenReturn(List.of(
                        candidateRow(10L, 42L, "general", 7L, "bob@example.com", "ALL", wm, 1L, tMid, tMid),
                        candidateRow(11L, 42L, "general", 8L, "carol@example.com", "ALL", wm, 1L, tNewest, tNewest)));
        when(convMemberRepo.findDueSelfDmEmailNotifications(now, cutoff, 15, 120, 2, true))
                .thenReturn(List.<Object[]>of(new Object[]{
                        99L, 500L, 1L, "alice@example.com", "UTC", null, null, wm, 1L, tOldest, tOldest
                }));

        var alice = new User("kc-alice", "alice", "alice@example.com", "Alice");
        alice.setEmailVerified(true);
        var selfConv = new ai.intellistream.chat.domain.Conversation(
                ai.intellistream.chat.domain.ConversationType.DIRECT, null, "1:1", alice);
        var selfMsg = new ai.intellistream.chat.domain.ConversationMessage(selfConv, alice, "Agent task done");
        when(convMsgRepo.findUnreadSelfDmSnippetsForEmail(eq(500L), eq(1L), eq(wm), eq(tOldest), any(Pageable.class)))
                .thenReturn(List.of(selfMsg));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), eq(7L), eq(wm), eq(tMid), eq(true), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "channel update")));

        int sent = merged.sendDueNotifications(now);

        // Oldest self-DM (11:00) and channel 1 (11:10) delivered; channel 2 (11:20) cut by batchSize=2.
        assertThat(sent).isEqualTo(2);
        verify(convMemberRepo).stampEmailNotified(99L, now, tOldest);
        verify(memberRepo).stampEmailNotified(10L, now, tMid);
        verify(memberRepo, never()).stampEmailNotified(eq(11L), any(), any());

        // Self-DM empty snippets -> skipped without sending; AddressException -> stamped rejected;
        // DataAccessException on stampSelfDmSent -> aborts remaining; MailAuthenticationException -> aborts.
        var convMemberRepo2 = mock(ai.intellistream.chat.repository.ConversationMemberRepository.class);
        var convMsgRepo2 = mock(ai.intellistream.chat.repository.ConversationMessageRepository.class);
        var delivery2 = mock(MailDelivery.class);
        when(delivery2.isAvailable()).thenReturn(true);
        var bf2 = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        bf2.addBean("convMembers", convMemberRepo2);
        bf2.addBean("convMessages", convMsgRepo2);
        props.setBatchSize(10);
        var merged2 = new UnreadEmailNotificationService(
                memberRepo, messageRepo,
                bf2.getBeanProvider(ai.intellistream.chat.repository.ConversationMemberRepository.class),
                bf2.getBeanProvider(ai.intellistream.chat.repository.ConversationMessageRepository.class),
                appSettings, props, delivery2, txManager, "UTC");
        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 10, true)).thenReturn(List.of());
        when(convMemberRepo2.findDueSelfDmEmailNotifications(now, cutoff, 15, 120, 10, true))
                .thenReturn(List.of(
                        new Object[]{101L, 501L, 1L, "empty@example.com", "UTC", null, null, wm, 1L, tOldest, tOldest},
                        new Object[]{102L, 502L, 2L, "bad-addr", "UTC", null, null, wm, 1L, tMid, tMid},
                        new Object[]{103L, 503L, 3L, "auth-abort@example.com", "UTC", null, null, wm, 1L, tNewest, tNewest},
                        new Object[]{104L, 504L, 4L, "never-reached@example.com", "UTC", null, null, wm, 1L, tNewest.plusSeconds(10), tNewest.plusSeconds(10)}));
        when(convMsgRepo2.findUnreadSelfDmSnippetsForEmail(eq(501L), any(), any(), any(), any())).thenReturn(List.of());
        when(convMsgRepo2.findUnreadSelfDmSnippetsForEmail(eq(502L), any(), any(), any(), any())).thenReturn(List.of(selfMsg));
        when(convMsgRepo2.findUnreadSelfDmSnippetsForEmail(eq(503L), any(), any(), any(), any())).thenReturn(List.of(selfMsg));
        doThrow(new AddressException("bad")).when(delivery2).send(anyString(), anyString(), eq("bad-addr"), anyString(), anyString(), anyString());
        doThrow(new MailAuthenticationException("bad creds")).when(delivery2).send(anyString(), anyString(), eq("auth-abort@example.com"), anyString(), anyString(), anyString());

        assertThat(merged2.sendDueNotifications(now)).isZero();
        verify(convMemberRepo2, never()).stampEmailNotified(eq(101L), any(), any());
        verify(convMemberRepo2).stampEmailNotified(102L, now, tMid);
        verify(convMemberRepo2, never()).stampEmailNotified(eq(103L), any(), any());
        verify(delivery2, never()).send(anyString(), anyString(), eq("never-reached@example.com"), anyString(), anyString(), anyString());
    }

    @Test
    void forwardsRequireVerifiedEmailPropertyAndSuppressesUnverifiedSelfDmSnippets() throws Exception {
        assertThat(new MailProperties().isRequireVerifiedEmail()).isTrue();

        var convMemberRepo = mock(ai.intellistream.chat.repository.ConversationMemberRepository.class);
        var convMsgRepo = mock(ai.intellistream.chat.repository.ConversationMessageRepository.class);
        var bf = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        bf.addBean("convMembers", convMemberRepo);
        bf.addBean("convMessages", convMsgRepo);
        var txManager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
        var sweep = new UnreadEmailNotificationService(
                memberRepo, messageRepo,
                bf.getBeanProvider(ai.intellistream.chat.repository.ConversationMemberRepository.class),
                bf.getBeanProvider(ai.intellistream.chat.repository.ConversationMessageRepository.class),
                appSettings, props, delivery, txManager, "UTC");

        var now = Instant.parse("2026-12-09T12:00:00Z");
        var cutoff = now.minusSeconds(48 * 3600L);
        var wm = Instant.parse("2026-12-09T11:00:00Z");
        var oldest = Instant.parse("2026-12-09T11:30:00Z");

        // With default requireVerifiedEmail=true: an unverified self-DM author caught at snippet load is skipped.
        var unverifiedAlice = new User("kc-alice", "alice", "alice@example.com", "Alice");
        var selfConv = new ai.intellistream.chat.domain.Conversation(
                ai.intellistream.chat.domain.ConversationType.DIRECT, null, "1:1", unverifiedAlice);
        var selfMsg = new ai.intellistream.chat.domain.ConversationMessage(selfConv, unverifiedAlice, "Agent alert");
        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, true)).thenReturn(List.of());
        when(convMemberRepo.findDueSelfDmEmailNotifications(now, cutoff, 15, 120, 100, true))
                .thenReturn(List.<Object[]>of(new Object[]{
                        99L, 500L, 1L, "alice@example.com", "UTC", null, null, wm, 1L, oldest, oldest
                }));
        when(convMsgRepo.findUnreadSelfDmSnippetsForEmail(eq(500L), eq(1L), eq(wm), eq(oldest), any(Pageable.class)))
                .thenReturn(List.of(selfMsg));

        assertThat(sweep.sendDueNotifications(now)).isZero();
        verify(delivery, never()).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        // With requireVerifiedEmail=false: flag is forwarded as false to all queries and unverified self-DM sends.
        props.setRequireVerifiedEmail(false);
        when(memberRepo.findDueEmailNotifications(now, cutoff, 15, 120, 100, false))
                .thenReturn(List.<Object[]>of(candidateRow(10L, 42L, "general", 7L, "bob@example.com",
                        "ALL", wm, 1L, oldest, oldest)));
        when(messageRepo.findUnreadSnippetsForEmail(eq(42L), eq(7L), eq(wm), eq(oldest), eq(false), any(Pageable.class)))
                .thenReturn(List.of(sampleMessage("alice", "hello")));
        when(convMemberRepo.findDueSelfDmEmailNotifications(now, cutoff, 15, 120, 100, false))
                .thenReturn(List.<Object[]>of(new Object[]{
                        99L, 500L, 1L, "alice@example.com", "UTC", null, null, wm, 1L, oldest, oldest
                }));

        assertThat(sweep.sendDueNotifications(now)).isEqualTo(2);
        verify(memberRepo).findDueEmailNotifications(now, cutoff, 15, 120, 100, false);
        verify(messageRepo).findUnreadSnippetsForEmail(eq(42L), eq(7L), eq(wm), eq(oldest), eq(false), any(Pageable.class));
        verify(convMemberRepo).findDueSelfDmEmailNotifications(now, cutoff, 15, 120, 100, false);
    }
}
