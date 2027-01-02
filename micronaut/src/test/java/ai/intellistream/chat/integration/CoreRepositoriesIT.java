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

import ai.intellistream.chat.domain.*;
import ai.intellistream.chat.repository.*;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies every Micronaut Data JDBC {@code @MappedEntity} and {@code @JdbcRepository} against
 * real PostgreSQL 18 with all Flyway migrations applied (zero Hibernate, zero H2).
 */
@MicronautTest(transactional = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CoreRepositoriesIT implements TestPropertyProvider {

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:19-alpine")
            .withDatabaseName("intellistream_chat")
            .withUsername("ichat_role")
            .withPassword("ichat_role");

    static {
        POSTGRES.start();
    }

    @Override
    public Map<String, String> getProperties() {
        return Map.of(
                "datasources.default.url", POSTGRES.getJdbcUrl(),
                "datasources.default.username", POSTGRES.getUsername(),
                "datasources.default.password", POSTGRES.getPassword(),
                "ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm",
                "micronaut.security.oauth2.clients.keycloak.client-secret", "test-oidc-secret"
        );
    }

    @Inject SynchronousTransactionManager<Connection> tx;
    @Inject UserRepository users;
    @Inject UserStorageRepository storages;
    @Inject UserPresenceRepository presences;
    @Inject ChannelRepository channels;
    @Inject ChannelMemberRepository channelMembers;
    @Inject ChannelReadRepository channelReads;
    @Inject MessageRepository messages;
    @Inject AttachmentRepository attachments;
    @Inject MessageMentionRepository mentions;
    @Inject MessageReactionRepository reactions;
    @Inject MessageSaveRepository saves;
    @Inject ConversationRepository conversations;
    @Inject ConversationMemberRepository conversationMembers;
    @Inject ConversationMessageRepository conversationMessages;
    @Inject ConversationAttachmentRepository conversationAttachments;
    @Inject ConversationReactionRepository conversationReactions;
    @Inject ApiKeyRepository apiKeys;
    @Inject AppSettingsRepository appSettings;
    @Inject AdminAuditRepository adminAudits;
    @Inject LinkPreviewRepository linkPreviews;
    @Inject PollRepository polls;
    @Inject PollOptionRepository pollOptions;
    @Inject PollVoteRepository pollVotes;
    @Inject ReminderRepository reminders;
    @Inject SecretShareRepository secrets;

    @Test
    void exercisesCoreChannelMessageAttachmentStorageAndLockingQueries() {
        long t = Tenant.DEFAULT_TENANT_ID;
        var alice = users.save(User.createNew(t, "sub-alice", "alice", "alice@example.test", true, "Alice", true));
        var bob = users.save(User.createNew(t, "sub-bob", "bob", "bob@example.test", true, "Bob", false));
        assertThat(alice.id()).isNotNull();
        assertThat(users.findByTenantIdAndSubject(t, "sub-alice")).isPresent();
        assertThat(users.findByTenantIdAndEmailIgnoreCase(t, "ALICE@EXAMPLE.TEST")).hasSize(1);

        // UserStorage atomic upsert (no prior row) + signed delta floored at 0
        var now = Instant.now();
        storages.addBytes(t, alice.id(), 1500L, now);
        assertThat(storages.findByUserId(alice.id())).get().extracting(UserStorage::bytesUsed).isEqualTo(1500L);
        storages.addBytes(t, alice.id(), -500L, now);
        assertThat(storages.findByUserId(alice.id())).get().extracting(UserStorage::bytesUsed).isEqualTo(1000L);
        // Floor at zero via both addBytes and releaseBytes
        storages.addBytes(t, alice.id(), -9999L, now);
        assertThat(storages.findByUserId(alice.id())).get().extracting(UserStorage::bytesUsed).isEqualTo(0L);
        storages.addBytes(t, alice.id(), 200L, now);
        assertThat(storages.releaseBytes(alice.id(), 9999L, now)).isEqualTo(1L);
        assertThat(storages.findByUserId(alice.id())).get().extracting(UserStorage::bytesUsed).isEqualTo(0L);

        // Channel + members + reads
        var general = channels.save(Channel.createNew(t, "general", "General", "Main room", ChannelType.PUBLIC, alice.id()));
        channelMembers.save(ChannelMember.createNew(t, general.id(), alice.id(), ChannelRole.ADMIN));
        channelMembers.save(ChannelMember.createNew(t, general.id(), bob.id(), ChannelRole.MEMBER));
        assertThat(channelMembers.findMemberUsernamesByChannelId(general.id()))
                .containsExactlyInAnyOrder("alice", "bob");
        channelReads.upsertLastRead(general.id(), alice.id(), now);
        channelReads.upsertLastRead(general.id(), alice.id(), now.plusSeconds(5));
        assertThat(channelReads.findByChannelIdAndUserId(general.id(), alice.id())).isPresent();

        // Messages, thread reply, soft delete filtering, reactions, mentions, saves
        var parent = messages.save(Message.createNew(t, general.id(), alice.id(), "Hello @bob", null));
        var reply = messages.save(Message.createNew(t, general.id(), bob.id(), "Reply!", parent.id()));
        var softDeleted = messages.save(Message.createNew(t, general.id(), bob.id(), "Moderated", null));
        messages.softDelete(softDeleted.id(), Instant.now(), alice.id());

        assertThat(messages.findLiveById(softDeleted.id())).isEmpty();
        tx.executeWrite(status -> {
            assertThat(messages.findByIdForUpdate(softDeleted.id())).isEmpty();
            assertThat(messages.findByIdForUpdate(parent.id())).isPresent();
            return null;
        });
        assertThat(messages.findRecentTopLevel(general.id(), 20)).extracting(Message::id).containsExactly(parent.id());
        assertThat(messages.findLiveReplies(parent.id())).extracting(Message::id).containsExactly(reply.id());

        mentions.save(MessageMention.createNew(parent.id(), bob.id()));
        assertThat(mentions.findByMessageId(parent.id())).hasSize(1);

        reactions.save(MessageReaction.createNew(parent.id(), bob.id(), "👍"));
        assertThat(reactions.findByMessageIdOrderByCreatedAtAsc(parent.id())).hasSize(1);

        saves.save(MessageSave.forChannelMessage(alice.id(), parent.id()));
        assertThat(saves.existsByUserIdAndMessageId(alice.id(), parent.id())).isTrue();

        // Attachments + tombstone filtering + reply inclusion + channel destroy lock chain inside transaction
        var liveAtt = attachments.save(Attachment.createNew(t, parent.id(), "a.bin", "application/octet-stream", 500L, "k-a"));
        var replyLiveAtt = attachments.save(Attachment.createNew(t, reply.id(), "r.bin", "application/octet-stream", 150L, "k-r"));
        var tombAtt = attachments.save(Attachment.createNew(t, reply.id(), "b.bin", "application/octet-stream", 250L, "k-b"));
        attachments.tombstone(tombAtt.id(), Instant.now(), bob.id(), "bob");

        tx.executeWrite(status -> {
            assertThat(attachments.lockByMessageIdsIncludingReplies(List.of(parent.id())))
                    .containsExactly(liveAtt.id(), replyLiveAtt.id(), tombAtt.id());
            assertThat(attachments.findLiveCreditsByMessageIdsIncludingReplies(List.of(parent.id())))
                    .containsExactly(
                            new AttachmentCreditRow(liveAtt.id(), alice.id(), 500L, "k-a"),
                            new AttachmentCreditRow(replyLiveAtt.id(), bob.id(), 150L, "k-r"));

            assertThat(channels.lockById(general.id())).contains(general.id());
            var lockedMsgIds = messages.lockIdsByChannel(general.id());
            assertThat(lockedMsgIds).containsExactly(parent.id(), reply.id(), softDeleted.id());
            var lockedAttIds = attachments.lockByChannel(general.id());
            assertThat(lockedAttIds).containsExactly(liveAtt.id(), replyLiveAtt.id(), tombAtt.id());

            var credits = attachments.findLiveCreditsByChannel(general.id());
            assertThat(credits).containsExactly(
                    new AttachmentCreditRow(liveAtt.id(), alice.id(), 500L, "k-a"),
                    new AttachmentCreditRow(replyLiveAtt.id(), bob.id(), 150L, "k-r"));

            assertThat(channels.deleteChannelById(general.id())).isEqualTo(1L);
            return null;
        });

        assertThat(channels.findById(general.id())).isEmpty();
    }

    @Test
    void exercisesConversationAndSecondaryFeatureRepositories() {
        long t = Tenant.DEFAULT_TENANT_ID;
        var carol = users.save(User.createNew(t, "sub-carol", "carol", "carol@example.test", true, "Carol", true));
        var dave = users.save(User.createNew(t, "sub-dave", "dave", "dave@example.test", true, "Dave", false));

        // Direct message conversation + thread + attachment + reaction + lock chain
        var dm = conversations.save(Conversation.createNew(t, ConversationType.DIRECT, null,
                carol.id() + ":" + dave.id(), carol.id()));
        conversationMembers.save(ConversationMember.createNew(t, dm.id(), carol.id()));
        conversationMembers.save(ConversationMember.createNew(t, dm.id(), dave.id()));
        assertThat(conversationMembers.findMemberUsernamesByConversationId(dm.id()))
                .containsExactlyInAnyOrder("carol", "dave");

        var dmParent = conversationMessages.save(ConversationMessage.createNew(t, dm.id(), carol.id(), "Hi Dave", null));
        var dmReply = conversationMessages.save(ConversationMessage.createNew(t, dm.id(), dave.id(), "Hey!", dmParent.id()));
        var dmAtt = conversationAttachments.save(ConversationAttachment.createNew(t,
                dmReply.id(), "doc.pdf", "application/pdf", 700L, "dm-k-1"));
        conversationReactions.save(ConversationReaction.createNew(dmParent.id(), dave.id(), "🎉"));

        tx.executeWrite(status -> {
            assertThat(conversationMessages.findByIdForUpdate(dmParent.id())).isPresent();
            var replies = conversationMessages.lockReplyIdsByParentId(dmParent.id());
            assertThat(replies).containsExactly(dmReply.id());
            var doomed = List.of(dmParent.id(), dmReply.id());
            assertThat(conversationAttachments.lockByMessageIds(doomed)).containsExactly(dmAtt.id());
            assertThat(conversationAttachments.findLiveCreditsByMessageIds(doomed))
                    .containsExactly(new AttachmentCreditRow(dmAtt.id(), dave.id(), 700L, "dm-k-1"));
            conversationMessages.deleteByIdIn(doomed);
            return null;
        });
        assertThat(conversationMessages.findById(dmParent.id())).isEmpty();

        // Presence, AppSettings, ApiKey, AdminAudit, LinkPreview, Poll, Reminder, SecretShare
        presences.save(new UserPresence(carol.id(), "🚀", "Building Micronaut 5", null, PresenceKind.DND, Instant.now()));
        assertThat(presences.findById(carol.id())).isPresent();

        assertThat(appSettings.findById(t)).isPresent();

        var key = apiKeys.save(ApiKey.createNew(t, carol.id(), "cli", "ichat_1234", "a".repeat(64),
                Instant.now().plus(7, ChronoUnit.DAYS)));
        assertThat(apiKeys.countActiveByTenantIdAndUserId(t, carol.id(), Instant.now())).isEqualTo(1L);
        assertThat(apiKeys.revokeForTenant(key.id(), t, carol.id(), Instant.now())).isEqualTo(1L);
        assertThat(apiKeys.countActiveByTenantIdAndUserId(t, carol.id(), Instant.now())).isEqualTo(0L);

        adminAudits.save(AdminAudit.createNew(t, carol.id(), "TEST_ACTION", dave.id(), "ref-1", "ok"));
        // System audit rows have NULL actor_id (e.g., retention purge).
        adminAudits.save(AdminAudit.createNew(t, null, "RETENTION_PURGE", null, null, "purged 0"));
        assertThat(adminAudits.findRecent(t, 10))
                .extracting(AdminAudit::action)
                .contains("TEST_ACTION", "RETENTION_PURGE");

        // Users with NULL email and NULL display_name round-trip cleanly (including updateIdentity).
        var noEmailUser = users.save(User.createNew(t, "sub-null", "nouser", null, false, null, false));
        assertThat(users.findById(noEmailUser.id())).get().satisfies(u -> {
            assertThat(u.email()).isNull();
            assertThat(u.displayName()).isNull();
        });
        users.updateIdentity(noEmailUser.id(), "sub-null", "nouser", null, false, null, false);

        linkPreviews.save(new LinkPreview(null, t, "b".repeat(64), "https://example.com",
                LinkPreview.Status.FETCHED, "Example", "Desc", "Example", null, null,
                Instant.now(), Instant.now()));
        assertThat(linkPreviews.findByTenantIdAndUrlHash(t, "b".repeat(64))).isPresent();

        var ch = channels.save(Channel.createNew(t, "polls-room", "Polls", null, ChannelType.PUBLIC, carol.id()));
        var pollMsg = messages.save(Message.createNew(t, ch.id(), carol.id(), "Lunch?", null));
        var poll = polls.save(Poll.createNew(t, pollMsg.id(), "Lunch?"));
        var opt1 = pollOptions.save(PollOption.createNew(poll.id(), 0, "Tacos"));
        pollVotes.save(PollVote.createNew(poll.id(), opt1.id(), dave.id()));
        assertThat(pollOptions.findByPollIdOrderByPositionAsc(poll.id())).hasSize(1);
        assertThat(pollVotes.tallyByPollId(poll.id())).hasSize(1);

        var rem = reminders.save(Reminder.createNew(t, ch.id(), carol.id(), carol.id(),
                Instant.now().minusSeconds(10), "Standup"));
        // Channel-wide reminders have NULL target_id.
        var chanRem = reminders.save(Reminder.createNew(t, ch.id(), carol.id(), null,
                Instant.now().minusSeconds(5), "Channel standup"));
        tx.executeWrite(status -> {
            var due = reminders.findDueIds(Instant.now(), 10);
            assertThat(due).contains(rem.id(), chanRem.id());
            assertThat(reminders.markFired(rem.id(), Instant.now())).isEqualTo(1L);
            assertThat(reminders.markFired(chanRem.id(), Instant.now())).isEqualTo(1L);
            return null;
        });

        secrets.save(SecretShare.createNew(t, "sec1234567890123456789", carol.id(), "wifi",
                new byte[]{1, 2, 3}, new byte[32], SecretAudience.ANYONE, Instant.now().plus(1, ChronoUnit.DAYS)));
        assertThat(secrets.findByPublicId("sec1234567890123456789")).isPresent();
        assertThat(secrets.countWaitingByTenantIdAndCreator(t, carol.id(), Instant.now())).isEqualTo(1L);
    }
}
