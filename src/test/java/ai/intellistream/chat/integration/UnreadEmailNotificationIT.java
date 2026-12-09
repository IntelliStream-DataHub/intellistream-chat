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
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.ChannelService;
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
 * End-to-end Postgres integration tests for V17 unread-channel email notifications:
 * Flyway + Hibernate validation, three-tier preference inheritance, native Postgres candidate
 * discovery, repeat cooldown & read-reset, {@code notify_level} filtering, lookback cutoff,
 * rejoin watermark, exclusions (archived / suspended / blank email / disabled), TOCTOU snippet
 * suppression, and {@link UnreadEmailNotificationService#sendDueNotifications} JDBC mapping.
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
    @Autowired ChannelService channels;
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
        em.flush();
        return members.findDueEmailNotifications(now, now.minus(Duration.ofHours(48)), 15, 120, 100);
    }

    @Test
    void threeTierInheritancePersistsAndResolvesCorrectly() {
        var alice = newUser("alice");
        var inherited = newChannel("inherited", alice);
        var overridden = newChannel("overridden", alice);

        // Fresh user + memberships inherit server defaults (15m wait, 120m repeat, enabled),
        // and the YAML-bound MailProperties preserves the full default subject including #{channel}.
        assertThat(boundMailProperties.getSubject()).isEqualTo(MailProperties.DEFAULT_SUBJECT);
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
                ch.getId(), bob.getId(), now.minus(Duration.ofHours(1)), now, PageRequest.of(0, 5));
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
        var blankEmailUser = users.save(new User("kc-blank-" + SEQ.incrementAndGet(),
                "blank-" + SEQ.get(), "   ", "Blank"));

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
                mentionMsg.getCreatedAt(), PageRequest.of(0, 5));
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
}
