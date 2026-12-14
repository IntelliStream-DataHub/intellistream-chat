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

package ai.intellistream.chat.integration;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.mail.MailDelivery;
import ai.intellistream.chat.mail.MailProperties;
import ai.intellistream.chat.mail.UnreadEmailNotificationService;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.NotificationPreferenceService;
import ai.intellistream.chat.service.ReadStateService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end Postgres integration tests for V18/V20 unread channel and self-DM email notifications:
 * Flyway + Hibernate validation, three-tier preference inheritance, native Postgres candidate
 * discovery, repeat cooldown & read-reset, {@code notify_level} filtering, lookback cutoff,
 * rejoin watermark, exclusions (archived / suspended / blank email / disabled / peer & group DMs),
 * TOCTOU snippet suppression, and {@link UnreadEmailNotificationService#sendDueNotifications} JDBC mapping.
 */
@Testcontainers
@SpringBootTest(
        classes = IntegrationTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@Transactional
class UnreadEmailNotificationIT {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:18-alpine")
            .withDatabaseName("chat")
            .withUsername("chat")
            .withPassword("chat");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        TestLuceneDirs.register(registry);
    }

    @Autowired UserRepository users;
    @Autowired ChannelMemberRepository members;
    @Autowired MessageRepository messages;
    @Autowired ConversationMemberRepository conversationMembers;
    @Autowired ConversationMessageRepository conversationMessages;
    @Autowired ChannelService channels;
    @Autowired ConversationService conversations;
    @Autowired MessageService messageService;
    @Autowired NotificationPreferenceService notify;
    @Autowired ReadStateService readState;
    @Autowired AppSettingsService appSettings;
    @Autowired MailProperties boundMailProperties;
    @Autowired PlatformTransactionManager txManager;
    @PersistenceContext EntityManager em;

    private static final AtomicInteger SEQ = new AtomicInteger();

    private User newUser(String name) {
        var n = name + "-" + SEQ.incrementAndGet();
        var u = new User("kc-" + n, n, n + "@example.com", n);
        u.setEmailVerified(true);
        return users.save(u);
    }

    private User newUnverifiedUser(String name) {
        var n = name + "-" + SEQ.incrementAndGet();
        return users.save(new User("kc-" + n, n, n + "@example.com", n));
    }

    private Channel newChannel(String name, User owner) {
        return channels.create(name + "-" + SEQ.incrementAndGet(), null, ChannelType.PUBLIC, owner);
    }

    private void backdateJoin(Channel channel, User user, Instant joinedAt) {
        em.flush();
        em.createNativeQuery("""
                        update channel_members
                           set joined_at = :joinedAt
                         where channel_id = :channelId and user_id = :userId
                        """)
                .setParameter("joinedAt", Timestamp.from(joinedAt))
                .setParameter("channelId", channel.getId())
                .setParameter("userId", user.getId())
                .executeUpdate();
        em.clear();
    }

    private Message postAt(Channel channel, User author, String body, Instant createdAt) {
        var msg = messageService.post(channel, author, body);
        em.flush();
        em.createNativeQuery("update messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(createdAt))
                .setParameter("id", msg.getId())
                .executeUpdate();
        em.clear();
        return messages.findById(msg.getId()).orElseThrow();
    }

    private List<Object[]> findDue(Instant now) {
        return findDue(now, true);
    }

    private List<Object[]> findDue(Instant now, boolean requireVerifiedEmail) {
        em.flush();
        return members.findDueEmailNotifications(now, now.minus(Duration.ofHours(48)), 15, 120, 100, requireVerifiedEmail);
    }

    @Test
    void threeTierInheritancePersistsAndResolvesCorrectly() {
        var alice = newUser("alice");
        var inherited = newChannel("inherited", alice);
        var overridden = newChannel("overridden", alice);

        // Fresh user + memberships inherit server defaults (15m wait, 120m repeat, enabled),
        // and the YAML-bound MailProperties preserves the full default subject including #{channel}.
        assertThat(boundMailProperties.getSubject()).isEqualTo(MailProperties.DEFAULT_SUBJECT);
        assertThat(boundMailProperties.isRequireVerifiedEmail()).isTrue();
        var initial = notify.emailFor(inherited, alice);
        assertThat(initial.enabled()).isNull();
        assertThat(initial.effectiveEnabled()).isTrue();
        assertThat(initial.effectiveDelayMinutes()).isEqualTo(15);
        assertThat(initial.effectiveRepeatMinutes()).isEqualTo(120);

        // Override account default -> inherited channel moves, overridden channel keeps its values.
        notify.setEmailFor(overridden, alice, true, 5, 60);
        notify.setAccountEmailDefault(alice, true, 30, 180);
        em.flush();
        em.clear();

        var freshAlice = users.findById(alice.getId()).orElseThrow();
        var freshInherited = channels.requireById(inherited.getId());
        var freshOverridden = channels.requireById(overridden.getId());

        var inheritedDto = notify.emailFor(freshInherited, freshAlice);
        assertThat(inheritedDto.delayMinutes()).isNull();
        assertThat(inheritedDto.effectiveDelayMinutes()).isEqualTo(30);
        assertThat(inheritedDto.effectiveRepeatMinutes()).isEqualTo(180);

        var overriddenDto = notify.emailFor(freshOverridden, freshAlice);
        assertThat(overriddenDto.effectiveDelayMinutes()).isEqualTo(5);
        assertThat(overriddenDto.effectiveRepeatMinutes()).isEqualTo(60);
    }

    @Test
    void waitDelayThresholdRepeatCooldownAndReadReset() {
        var now = Instant.now();
        var alice = newUser("alice");
        var bob = newUser("bob");
        var ch = newChannel("ops", alice);
        channels.join(ch, bob);
        notify.setLevelFor(ch, bob, NotificationLevel.ALL);
        backdateJoin(ch, bob, now.minus(Duration.ofHours(6)));

        // Message 10 min ago -> NOT due for default 15 min delay.
        var m1 = postAt(ch, alice, "ping one", now.minus(Duration.ofMinutes(10)));
        assertThat(findDue(now)).isEmpty();

        // Lower per-channel wait delay to 5 min -> now due!
        notify.setEmailFor(ch, bob, true, 5, null);
        var due1 = findDue(now);
        assertThat(due1).hasSize(1);
        long memberId = ((Number) due1.getFirst()[0]).longValue();
        assertThat(((Number) due1.getFirst()[10]).longValue()).isEqualTo(1L);

        // Stamp notified at now - 30 min (within 120 min repeat cooldown) covering m1.
        members.stampEmailNotified(memberId, now.minus(Duration.ofMinutes(30)), m1.getCreatedAt());
        em.flush();

        // Same messages already emailed -> NOT due.
        assertThat(findDue(now)).isEmpty();

        // Newer unread message arrives 8 min ago, but repeat window is still 120 min (only 30 min elapsed) -> NOT due.
        postAt(ch, alice, "ping two", now.minus(Duration.ofMinutes(8)));
        assertThat(findDue(now)).isEmpty();

        // Reading the channel while STILL inside the 120m repeat cooldown resets the streak
        // (and suppresses the TOCTOU snippet query for messages already read).
        readState.markRead(channels.requireById(ch.getId()), users.findById(bob.getId()).orElseThrow());
        em.flush();
        assertThat(findDue(now)).isEmpty();
        var snippetsAfterRead = messages.findUnreadSnippetsForEmail(
                ch.getId(), bob.getId(), now.minus(Duration.ofHours(1)), now, true, PageRequest.of(0, 5));
        assertThat(snippetsAfterRead).isEmpty();

        // A follow-up message after reading becomes due after just the 5m wait delay — without
        // waiting for the 120m repeat cooldown (proving last_read_at >= last_notified_at reset).
        var afterRead = Instant.now().plus(Duration.ofSeconds(5));
        postAt(ch, alice, "ping three after read", afterRead);
        assertThat(findDue(afterRead.plus(Duration.ofMinutes(6)))).hasSize(1);

        // And separately: without a read, advancing last_email_notified_at past 120m allows repeat.
        var bob2 = newUser("bob-repeat");
        channels.join(ch, bob2);
        notify.setLevelFor(ch, bob2, NotificationLevel.ALL);
        notify.setEmailFor(ch, bob2, true, 5, 120);
        backdateJoin(ch, bob2, now.minus(Duration.ofHours(6)));
        long memberId2 = members.findByChannelAndUser(channels.requireById(ch.getId()),
                users.findById(bob2.getId()).orElseThrow()).orElseThrow().getId();
        members.stampEmailNotified(memberId2, now.minus(Duration.ofMinutes(130)), m1.getCreatedAt());
        assertThat(findDue(now)).hasSize(1);
    }

    @Test
    void respectsNotifyLevelMentionsAndNoneAndExclusions() {
        var now = Instant.now();
        var alice = newUser("alice");
        var mentionsUser = newUser("mentions");
        var mutedUser = newUser("muted");
        var disabledUser = newUser("disabled");
        var suspendedUser = newUser("suspended");
        var blankEmail = new User("kc-blank-" + SEQ.incrementAndGet(),
                "blank-" + SEQ.get(), "   ", "Blank");
        // Verified, so that what keeps this user out is the blank address and nothing else.
        blankEmail.setEmailVerified(true);
        var blankEmailUser = users.save(blankEmail);

        var ch = newChannel("alerts", alice);
        for (var u : List.of(mentionsUser, mutedUser, disabledUser, suspendedUser, blankEmailUser)) {
            channels.join(ch, u);
            backdateJoin(ch, u, now.minus(Duration.ofHours(6)));
        }

        notify.setLevelFor(ch, mentionsUser, NotificationLevel.MENTIONS);
        notify.setLevelFor(ch, mutedUser, NotificationLevel.NONE);
        notify.setLevelFor(ch, disabledUser, NotificationLevel.ALL);
        notify.setEmailFor(ch, disabledUser, false, null, null);
        notify.setLevelFor(ch, suspendedUser, NotificationLevel.ALL);
        notify.setLevelFor(ch, blankEmailUser, NotificationLevel.ALL);
        suspendedUser.suspend(alice, "banned");
        users.save(suspendedUser);

        // Plain message 25 min ago -> NONE of these users should trigger (mentionsUser wasn't mentioned).
        postAt(ch, alice, "general chatter", now.minus(Duration.ofMinutes(25)));
        assertThat(findDue(now)).isEmpty();

        // Message mentioning mentionsUser 20 min ago -> ONLY mentionsUser triggers, with count=1.
        var mentionMsg = postAt(ch, alice, "hey @" + mentionsUser.getUsername() + " please check",
                now.minus(Duration.ofMinutes(20)));
        var due = findDue(now);
        assertThat(due).hasSize(1);
        assertThat(((Number) due.getFirst()[3]).longValue()).isEqualTo(mentionsUser.getId());
        assertThat(String.valueOf(due.getFirst()[8])).isEqualTo("MENTIONS");
        assertThat(((Number) due.getFirst()[10]).longValue()).isEqualTo(1L);

        // Mention snippet query returns only the mention message, not the general chatter.
        var mentionSnippets = messages.findUnreadMentionSnippetsForEmail(
                ch.getId(), mentionsUser.getId(), now.minus(Duration.ofHours(5)),
                mentionMsg.getCreatedAt(), true, PageRequest.of(0, 5));
        assertThat(mentionSnippets).extracting(Message::getId).containsExactly(mentionMsg.getId());

        // Archiving the channel excludes it immediately.
        channels.archive(channels.requireById(ch.getId()), users.findById(alice.getId()).orElseThrow());
        assertThat(findDue(now)).isEmpty();
    }

    @Test
    void lookbackCutoffReEnableWatermarkAndRejoinPreventRetroactiveEmailFlood() {
        var now = Instant.now();
        var alice = newUser("alice");
        var bob = newUser("bob");
        var inheritingCh = newChannel("history", alice);
        var pinnedCh = newChannel("pinned-on", alice);
        channels.join(inheritingCh, bob);
        channels.join(pinnedCh, bob);
        notify.setLevelFor(inheritingCh, bob, NotificationLevel.ALL);
        notify.setLevelFor(pinnedCh, bob, NotificationLevel.ALL);
        notify.setEmailFor(pinnedCh, bob, true, null, null);
        backdateJoin(inheritingCh, bob, now.minus(Duration.ofHours(100)));
        backdateJoin(pinnedCh, bob, now.minus(Duration.ofHours(100)));

        // Message older than 48h lookback cutoff is ignored.
        postAt(inheritingCh, alice, "ancient message", now.minus(Duration.ofHours(60)));
        assertThat(findDue(now)).isEmpty();

        // User disables email globally, receives unread messages 30 min ago in both channels,
        // then re-enables email globally: inheriting channel's backlog is watermarked, while
        // the explicitly-enabled channel is NOT swallowed.
        notify.setAccountEmailDefault(bob, false, null, null);
        postAt(inheritingCh, alice, "posted while disabled", now.minus(Duration.ofMinutes(30)));
        postAt(pinnedCh, alice, "pinned channel message", now.minus(Duration.ofMinutes(30)));

        notify.setAccountEmailDefault(users.findById(bob.getId()).orElseThrow(), true, null, null);
        var due = findDue(now);
        assertThat(due).hasSize(1);
        assertThat(((Number) due.getFirst()[1]).longValue()).isEqualTo(pinnedCh.getId());

        // Rejoining a channel with an older channel_reads row must respect the new joined_at
        // and never retroactively email messages posted while the user was not a member.
        var rejoinCh = newChannel("rejoin", alice);
        channels.join(rejoinCh, bob);
        readState.markRead(channels.requireById(rejoinCh.getId()), users.findById(bob.getId()).orElseThrow());
        em.flush();
        em.createNativeQuery("update channel_reads set last_read_at = :ts where channel_id = :ch and user_id = :u")
                .setParameter("ts", Timestamp.from(now.minus(Duration.ofHours(4))))
                .setParameter("ch", rejoinCh.getId())
                .setParameter("u", bob.getId())
                .executeUpdate();
        channels.leave(channels.requireById(rejoinCh.getId()), users.findById(bob.getId()).orElseThrow());
        postAt(rejoinCh, alice, "posted while bob was away", now.minus(Duration.ofHours(2)));
        channels.join(channels.requireById(rejoinCh.getId()), users.findById(bob.getId()).orElseThrow());
        notify.setLevelFor(channels.requireById(rejoinCh.getId()),
                users.findById(bob.getId()).orElseThrow(), NotificationLevel.ALL);
        // Only pinnedCh is still due; rejoinCh is NOT due because joined_at is now > message time.
        var afterRejoin = findDue(now);
        assertThat(afterRejoin)
                .extracting(r -> ((Number) r[1]).longValue())
                .containsExactly(pinnedCh.getId());
    }

    @Test
    void serviceSweepEndToEndAgainstPostgresMapsRowsAndStampsMonotonically() throws Exception {
        var now = Instant.now();
        var alice = newUser("alice-e2e");
        var bob = newUser("bob-e2e");
        var ch = newChannel("deploy-e2e", alice);
        channels.join(ch, bob);
        notify.setLevelFor(ch, bob, NotificationLevel.ALL);
        backdateJoin(ch, bob, now.minus(Duration.ofHours(3)));

        postAt(ch, alice, "first alert", now.minus(Duration.ofMinutes(25)));
        postAt(ch, alice, "second alert", now.minus(Duration.ofMinutes(20)));

        var props = new MailProperties();
        props.setEnabled(true);
        props.setHost("smtp.example.com");
        props.setFrom("no-reply@example.com");
        props.setBaseUrl("https://chat.example.com");

        var delivered = new ArrayList<String>();
        var delivery = mock(MailDelivery.class);
        when(delivery.isAvailable()).thenReturn(true);
        doAnswer(inv -> {
            delivered.add(inv.getArgument(2) + " | " + inv.getArgument(3) + " | " + inv.getArgument(4));
            return null;
        }).when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        var service = new UnreadEmailNotificationService(
                members, messages, appSettings, props, delivery, txManager, "UTC");

        assertThat(service.sendDueNotifications(now)).isEqualTo(1);
        assertThat(delivered).singleElement().asString()
                .contains(bob.getEmail())
                .contains("2 unread in #" + ch.getName())
                .contains("first alert")
                .contains("second alert")
                .contains("https://chat.example.com/channels/" + ch.getId());

        // Second sweep immediately after sees the stamped watermark and sends nothing.
        assertThat(service.sendDueNotifications(now)).isZero();

        // Attempting to stamp an earlier timestamp must never move watermarks backwards.
        var member = members.findByChannelAndUser(channels.requireById(ch.getId()),
                users.findById(bob.getId()).orElseThrow()).orElseThrow();
        var stampedNotifiedAt = member.getLastEmailNotifiedAt();
        var stampedMessageAt = member.getLastEmailMessageAt();
        assertThat(stampedNotifiedAt).isNotNull();
        assertThat(stampedMessageAt).isNotNull();

        members.stampEmailNotified(member.getId(),
                stampedNotifiedAt.minus(Duration.ofHours(1)),
                stampedMessageAt.minus(Duration.ofHours(1)));
        var reread = members.findByChannelAndUser(channels.requireById(ch.getId()),
                users.findById(bob.getId()).orElseThrow()).orElseThrow();
        assertThat(reread.getLastEmailNotifiedAt()).isEqualTo(stampedNotifiedAt);
        assertThat(reread.getLastEmailMessageAt()).isEqualTo(stampedMessageAt);
    }

    @Test
    void selfDmUnreadEmailSweepDeliversExcludesPeerDmsAndHonoursRepeatReadMuteAndReEnableWatermark() throws Exception {
        var alice = newUser("alice-selfdm");
        var bob = newUser("bob-selfdm");
        var carol = newUser("carol-selfdm");

        var selfConv = conversations.directBetween(alice, alice);
        var peerDm = conversations.directBetween(alice, bob);
        var groupDm = conversations.createGroup("Team DM", alice, List.of(bob, carol));

        var now = Instant.now();
        var selfMsg = conversations.post(selfConv, alice, "Nightly ETL pipeline completed with 0 errors.");
        var peerMsg = conversations.post(peerDm, bob, "Regular 1:1 DM should not trigger self-DM sweep.");
        var groupMsg = conversations.post(groupDm, carol, "Group DM should not trigger self-DM sweep.");
        em.flush();
        for (var id : List.of(selfMsg.getId(), peerMsg.getId(), groupMsg.getId())) {
            em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                    .setParameter("ts", Timestamp.from(now.minus(Duration.ofMinutes(20))))
                    .setParameter("id", id)
                    .executeUpdate();
        }
        em.clear();

        var props = new MailProperties();
        props.setEnabled(true);
        props.setHost("smtp.example.com");
        props.setFrom("no-reply@example.com");
        props.setBaseUrl("https://chat.example.com");

        var delivered = new ArrayList<String>();
        var delivery = mock(MailDelivery.class);
        when(delivery.isAvailable()).thenReturn(true);
        doAnswer(inv -> {
            delivered.add(inv.getArgument(2) + " | " + inv.getArgument(3) + " | " + inv.getArgument(4));
            return null;
        }).when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        var bf = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        bf.addBean("convMembers", conversationMembers);
        bf.addBean("convMessages", conversationMessages);
        var service = new UnreadEmailNotificationService(
                members, messages,
                bf.getBeanProvider(ConversationMemberRepository.class),
                bf.getBeanProvider(ConversationMessageRepository.class),
                appSettings, props, delivery, txManager, "UTC");

        // Only Alice's self-DM qualifies (peer 1:1 DM and group DM are excluded).
        assertThat(service.sendDueNotifications(now)).isEqualTo(1);
        assertThat(delivered).singleElement().asString()
                .contains(alice.getEmail())
                .contains("Direct message (You)")
                .contains("Nightly ETL pipeline completed")
                .contains("https://chat.example.com/conversations/" + selfConv.getId());

        // Immediate second sweep sends nothing (watermark stamped).
        assertThat(service.sendDueNotifications(now.plusSeconds(30))).isZero();

        // A newer message during the 2-hour repeat cooldown is held back until the cooldown elapses.
        var secondMsg = conversations.post(selfConv, alice, "Follow-up deploy alert.");
        em.flush();
        em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(now.plus(Duration.ofMinutes(30))))
                .setParameter("id", secondMsg.getId())
                .executeUpdate();
        em.clear();
        assertThat(service.sendDueNotifications(now.plus(Duration.ofMinutes(60)))).isZero();
        assertThat(service.sendDueNotifications(now.plus(Duration.ofMinutes(125)))).isEqualTo(1);

        // Marking the self-DM read clears unread AND resets the 2-hour repeat cooldown so a fresh
        // unread message arriving after markRead is emailed after the 15-minute wait (not held 2h).
        var readMsg = conversations.post(selfConv, alice, "Already read note.");
        em.flush();
        em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(now.plus(Duration.ofMinutes(130))))
                .setParameter("id", readMsg.getId())
                .executeUpdate();
        em.createNativeQuery("update conversation_members set last_read_at = :ts where conversation_id = :cid and user_id = :uid")
                .setParameter("ts", Timestamp.from(now.plus(Duration.ofMinutes(131))))
                .setParameter("cid", selfConv.getId())
                .setParameter("uid", alice.getId())
                .executeUpdate();
        em.clear();
        assertThat(service.sendDueNotifications(now.plus(Duration.ofMinutes(150)))).isZero();

        var afterReadMsg = conversations.post(selfConv, alice, "New agent alert right after read.");
        em.flush();
        em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(now.plus(Duration.ofMinutes(132))))
                .setParameter("id", afterReadMsg.getId())
                .executeUpdate();
        em.clear();
        // Only 25 min after the prior email (at +125m), well inside the 2h repeat window, yet
        // delivered immediately because last_read_at (+131m) >= last_email_notified_at (+125m).
        assertThat(service.sendDueNotifications(now.plus(Duration.ofMinutes(150)))).isEqualTo(1);

        // Per-conversation mute (NONE) suppresses self-DM emails even when account DM default is ALL.
        notify.setLevelFor(selfConv, alice, NotificationLevel.NONE);
        var mutedConvMsg = conversations.post(selfConv, alice, "Silenced by conversation mute NONE.");
        em.flush();
        em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(now.plus(Duration.ofHours(5))))
                .setParameter("id", mutedConvMsg.getId())
                .executeUpdate();
        em.clear();
        assertThat(service.sendDueNotifications(now.plus(Duration.ofHours(6)))).isZero();
        notify.setLevelFor(selfConv, alice, NotificationLevel.DEFAULT);

        // Account DM default NONE suppresses self-DM emails when conversation notify_level is DEFAULT.
        notify.setAccountDmDefault(alice, NotificationLevel.NONE);
        var mutedDefaultMsg = conversations.post(selfConv, alice, "Silenced by dm default NONE.");
        em.flush();
        em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(now.plus(Duration.ofHours(6))))
                .setParameter("id", mutedDefaultMsg.getId())
                .executeUpdate();
        em.clear();
        assertThat(service.sendDueNotifications(now.plus(Duration.ofHours(7)))).isZero();
        notify.setAccountDmDefault(alice, NotificationLevel.ALL);

        // Re-enabling global email seeds conversation_members.last_email_message_at so backlog from
        // while disabled is not retroactively emailed (fresh user with no last_read_at).
        var dave = newUser("dave-selfdm-reenable");
        var daveSelf = conversations.directBetween(dave, dave);
        notify.setAccountEmailDefault(dave, false, null, null);
        var disabledMsg = conversations.post(daveSelf, dave, "Arrived while email disabled.");
        em.flush();
        em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                .setParameter("ts", Timestamp.from(now.minus(Duration.ofMinutes(20))))
                .setParameter("id", disabledMsg.getId())
                .executeUpdate();
        em.clear();
        notify.setAccountEmailDefault(dave, true, null, null);
        em.flush();
        em.clear();
        assertThat(service.sendDueNotifications(now.plus(Duration.ofMinutes(30)))).isZero();
    }

    @Test
    void requireVerifiedEmailGatesChannelAndSelfDmRecipientsButAllowsPreferences() throws Exception {
        var now = Instant.now();
        var alice = newUser("alice-ver");
        var verified = newUser("verified-rcpt");
        var unverified = newUnverifiedUser("unverified-rcpt");

        // Unverified users may still read and change email notification preferences.
        var pref = notify.setAccountEmailDefault(unverified, true, 10, 60);
        assertThat(pref.effectiveEnabled()).isTrue();
        assertThat(pref.effectiveDelayMinutes()).isEqualTo(10);

        var ch = newChannel("verified-only", alice);
        for (var u : List.of(verified, unverified)) {
            channels.join(ch, u);
            notify.setLevelFor(ch, u, NotificationLevel.ALL);
            backdateJoin(ch, u, now.minus(Duration.ofHours(4)));
        }
        var chMsg = postAt(ch, alice, "hey @" + unverified.getUsername() + " deploy ready",
                now.minus(Duration.ofMinutes(25)));

        // Self-DMs for both verified and unverified users.
        var verifiedSelf = conversations.directBetween(verified, verified);
        var unverifiedSelf = conversations.directBetween(unverified, unverified);
        var vSelfMsg = conversations.post(verifiedSelf, verified, "Verified self-DM alert");
        var uSelfMsg = conversations.post(unverifiedSelf, unverified, "Unverified self-DM alert");
        em.flush();
        for (var id : List.of(vSelfMsg.getId(), uSelfMsg.getId())) {
            em.createNativeQuery("update conversation_messages set created_at = :ts where id = :id")
                    .setParameter("ts", Timestamp.from(now.minus(Duration.ofMinutes(25))))
                    .setParameter("id", id)
                    .executeUpdate();
        }
        em.clear();

        // Snippet TOCTOU queries respect requireVerifiedEmail on channel messages and mentions.
        assertThat(messages.findUnreadSnippetsForEmail(
                ch.getId(), unverified.getId(), now.minus(Duration.ofHours(1)), chMsg.getCreatedAt(),
                true, PageRequest.of(0, 5))).isEmpty();
        assertThat(messages.findUnreadMentionSnippetsForEmail(
                ch.getId(), unverified.getId(), now.minus(Duration.ofHours(1)), chMsg.getCreatedAt(),
                true, PageRequest.of(0, 5))).isEmpty();
        assertThat(messages.findUnreadSnippetsForEmail(
                ch.getId(), unverified.getId(), now.minus(Duration.ofHours(1)), chMsg.getCreatedAt(),
                false, PageRequest.of(0, 5))).hasSize(1);
        assertThat(messages.findUnreadMentionSnippetsForEmail(
                ch.getId(), unverified.getId(), now.minus(Duration.ofHours(1)), chMsg.getCreatedAt(),
                false, PageRequest.of(0, 5))).hasSize(1);

        var props = new MailProperties();
        props.setEnabled(true);
        props.setHost("smtp.example.com");
        props.setFrom("no-reply@example.com");
        props.setBaseUrl("https://chat.example.com");
        assertThat(props.isRequireVerifiedEmail()).isTrue();

        var deliveredTo = new ArrayList<String>();
        var delivery = mock(MailDelivery.class);
        when(delivery.isAvailable()).thenReturn(true);
        doAnswer(inv -> {
            deliveredTo.add(inv.getArgument(2) + " | " + inv.getArgument(3));
            return null;
        }).when(delivery).send(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        var bf = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        bf.addBean("convMembers", conversationMembers);
        bf.addBean("convMessages", conversationMessages);
        var service = new UnreadEmailNotificationService(
                members, messages,
                bf.getBeanProvider(ConversationMemberRepository.class),
                bf.getBeanProvider(ConversationMessageRepository.class),
                appSettings, props, delivery, txManager, "UTC");

        // Default (requireVerifiedEmail=true): only verified receives channel + self-DM mail;
        // unverified receives nothing.
        assertThat(service.sendDueNotifications(now)).isEqualTo(2);
        assertThat(deliveredTo)
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).startsWith(verified.getEmail() + " | "))
                .noneSatisfy(line -> assertThat(line).contains(unverified.getEmail()));

        // With requireVerifiedEmail=false: unverified receives both channel and self-DM mail
        // (verified was already watermark-stamped above).
        deliveredTo.clear();
        props.setRequireVerifiedEmail(false);
        assertThat(service.sendDueNotifications(now)).isEqualTo(2);
        assertThat(deliveredTo)
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).startsWith(unverified.getEmail() + " | "));
    }
}
