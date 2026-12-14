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

import ai.intellistream.chat.attachments.AttachmentBytes;
import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationAttachmentService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.UserFileService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Concurrency guard for attachment and message deletes: several threads racing to delete the same
 * row must serialize on {@code SELECT ... FOR UPDATE} so only the winner credits
 * {@code user_storage}.
 *
 * <p>Deliberately not {@code @Transactional} at class level (mirroring {@link InsertRaceIT}), so
 * setup writes commit and each racing thread invokes the {@code @Transactional} service method in
 * its own real Postgres transaction. Every scenario keeps a second 1,000-byte file on the account
 * so a double credit visibly eats into it instead of being masked by {@code user_storage}'s floor
 * at zero.
 */
@Testcontainers
@SpringBootTest(
        classes = IntegrationTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
class ConcurrentDeleteAccountingIT {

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
        registry.add("ichat.attachments.dir", () -> "build/test-attachments-delete-race");
        TestLuceneDirs.register(registry);
    }

    @Autowired UserRepository users;
    @Autowired ChannelService channels;
    @Autowired MessageService messages;
    @Autowired AttachmentService attachments;
    @Autowired ConversationService conversations;
    @Autowired ConversationAttachmentService conversationAttachments;
    @Autowired UserFileService userFiles;
    @Autowired StorageQuotaService quotas;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final int THREADS = 8;

    @Test
    void concurrentChannelFileDeletesCreditTheAccountExactlyOnce() throws Exception {
        var alice = newUser("alice");
        var room = newChannel(alice);
        var doomed = uploadChannel(room, alice, "doomed.bin", 512);
        uploadChannel(room, alice, "keep.bin", 1000);
        assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

        var outcome = raceDeletes(() -> userFiles.delete(alice, UserFileService.Scope.CHANNEL, doomed.getId()));

        assertThat(outcome.succeeded()).isEqualTo(1);
        assertThat(outcome.notFound()).isEqualTo(THREADS - 1);
        assertThat(quotas.usageFor(alice).bytesUsed())
                .as("concurrent deletes must credit the 512-byte attachment once, leaving keep.bin intact")
                .isEqualTo(1000);
    }

    @Test
    void concurrentConversationFileDeletesCreditTheAccountExactlyOnce() throws Exception {
        var alice = newUser("alice");
        var bob = newUser("bob");
        var dm = conversations.directBetween(alice, bob);
        var doomed = uploadConversation(dm, alice, "doomed-dm.bin", 512);
        uploadConversation(dm, alice, "keep-dm.bin", 1000);
        assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

        var outcome = raceDeletes(() -> userFiles.delete(alice, UserFileService.Scope.CONVERSATION, doomed.getId()));

        assertThat(outcome.succeeded()).isEqualTo(1);
        assertThat(outcome.notFound()).isEqualTo(THREADS - 1);
        assertThat(quotas.usageFor(alice).bytesUsed())
                .as("concurrent DM file deletes must credit the 512-byte attachment once")
                .isEqualTo(1000);
    }

    @Test
    void concurrentChannelMessageDeletesCreditTheAccountExactlyOnce() throws Exception {
        var alice = newUser("alice");
        var room = newChannel(alice);
        var doomed = uploadChannel(room, alice, "doomed-msg.bin", 512);
        uploadChannel(room, alice, "keep-msg.bin", 1000);
        assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

        var messageId = doomed.getMessage().getId();
        var outcome = raceDeletes(() -> messages.delete(messageId, alice));

        assertThat(outcome.succeeded()).isEqualTo(1);
        assertThat(outcome.notFound()).isEqualTo(THREADS - 1);
        assertThat(quotas.usageFor(alice).bytesUsed())
                .as("concurrent message deletes must credit the message's attachment once")
                .isEqualTo(1000);
    }

    /** A thread delete and the delete of one of its replies both remove the reply's file. */
    @Test
    void threadDeleteRacingAReplyDeleteCreditsTheReplysFileOnce() throws Exception {
        var alice = newUser("alice");
        var room = newChannel(alice);
        uploadChannel(room, alice, "keep-thread.bin", 1000);
        for (int round = 0; round < 12; round++) {
            var parent = uploadChannel(room, alice, "parent.bin", 300).getMessage();
            var reply = uploadChannel(room, alice, "reply.bin", 212).getMessage();
            jdbc.update("update messages set parent_id = ? where id = ?", parent.getId(), reply.getId());
            assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

            raceDifferent(() -> messages.delete(parent.getId(), alice),
                    () -> messages.delete(reply.getId(), alice));

            assertThat(quotas.usageFor(alice).bytesUsed())
                    .as("round %d: parent.bin and reply.bin credited once each", round)
                    .isEqualTo(1000);
        }
    }

    /** The file manager tombstones one attachment while its message is being deleted. */
    @Test
    void fileDeleteRacingItsMessageDeleteCreditsTheFileOnce() throws Exception {
        var alice = newUser("alice");
        var room = newChannel(alice);
        uploadChannel(room, alice, "keep-cross.bin", 1000);
        for (int round = 0; round < 12; round++) {
            var doomed = uploadChannel(room, alice, "cross.bin", 512);
            var messageId = doomed.getMessage().getId();
            assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

            raceDifferent(() -> userFiles.delete(alice, UserFileService.Scope.CHANNEL, doomed.getId()),
                    () -> messages.delete(messageId, alice));
            // Whichever lost may have left the message behind (a tombstoned file keeps its message).
            try {
                messages.delete(messageId, alice);
            } catch (ResourceNotFoundException alreadyGone) {
                // the message delete won
            }

            assertThat(quotas.usageFor(alice).bytesUsed())
                    .as("round %d: cross.bin credited once", round)
                    .isEqualTo(1000);
        }
    }

    @Test
    void dmDeleteRacingFileManagerDeleteCreditsOnce() throws Exception {
        var alice = newUser("dmcross-a");
        var bob = newUser("dmcross-b");
        var dm = conversations.directBetween(alice, bob);
        uploadConversation(dm, alice, "keep-dm.bin", 1000);

        for (int round = 0; round < 8; round++) {
            var doomed = uploadConversation(dm, alice, "race-dm.bin", 512);
            var messageId = doomed.getMessage().getId();
            assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

            raceDifferent(
                    () -> userFiles.delete(alice, UserFileService.Scope.CONVERSATION, doomed.getId()),
                    () -> conversations.deleteMessage(messageId, alice));
            try {
                conversations.deleteMessage(messageId, alice);
            } catch (ResourceNotFoundException alreadyGone) {
                // DM delete won
            }

            assertThat(quotas.usageFor(alice).bytesUsed())
                    .as("round %d: race-dm.bin credited once", round)
                    .isEqualTo(1000);
        }
    }

    @Test
    void channelDestroyRacingFileManagerDeleteCreditsOnce() throws Exception {
        var alice = newUser("destroy-a");
        var keeperRoom = newChannel(alice);
        uploadChannel(keeperRoom, alice, "keep-destroy.bin", 1000);

        for (int round = 0; round < 8; round++) {
            var doomedRoom = newChannel(alice);
            var doomed = uploadChannel(doomedRoom, alice, "doomed-ch.bin", 512);
            assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

            var adminAuth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                    "root", "n/a",
                    List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
            raceDifferent(
                    () -> userFiles.delete(alice, UserFileService.Scope.CHANNEL, doomed.getId()),
                    () -> {
                        org.springframework.security.core.context.SecurityContextHolder.getContext()
                                .setAuthentication(adminAuth);
                        try {
                            channels.destroy(doomedRoom, alice);
                            return Boolean.TRUE;
                        } finally {
                            org.springframework.security.core.context.SecurityContextHolder.clearContext();
                        }
                    });

            assertThat(quotas.usageFor(alice).bytesUsed())
                    .as("round %d: doomed-ch.bin credited once", round)
                    .isEqualTo(1000);
        }
    }

    /**
     * Channel destroy racing a single message delete in the same channel exercises the
     * {@code messages (by id) -> attachments (by id)} lock order guarded by
     * {@code MessageRepository.lockIdsByChannel}: without it, {@code MessageService.delete}
     * (messages -> attachments) and {@code ChannelService.destroy} (attachments -> cascade messages)
     * deadlock in Postgres.
     */
    @Test
    void channelDestroyRacingMessageDeleteCreditsOnceWithoutDeadlock() throws Exception {
        var alice = newUser("destroy-msg-a");
        var keeperRoom = newChannel(alice);
        uploadChannel(keeperRoom, alice, "keep-destroy-msg.bin", 1000);

        var adminAuth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "root", "n/a",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));

        // 8 rounds + 1 keeper = 9 channels created by alice (below the 10/hour channel-create cap).
        for (int round = 0; round < 8; round++) {
            var doomedRoom = newChannel(alice);
            var doomed = uploadChannel(doomedRoom, alice, "doomed-msg-ch.bin", 512);
            var messageId = doomed.getMessage().getId();
            assertThat(quotas.usageFor(alice).bytesUsed()).isEqualTo(1512);

            raceDifferent(
                    () -> messages.delete(messageId, alice),
                    () -> {
                        org.springframework.security.core.context.SecurityContextHolder.getContext()
                                .setAuthentication(adminAuth);
                        try {
                            channels.destroy(doomedRoom, alice);
                            return Boolean.TRUE;
                        } finally {
                            org.springframework.security.core.context.SecurityContextHolder.clearContext();
                        }
                    });

            assertThat(jdbc.queryForObject(
                    "select count(*) from channels where id = ?", Long.class, doomedRoom.getId()))
                    .as("round %d: channel destroy must have succeeded", round)
                    .isZero();
            assertThat(quotas.usageFor(alice).bytesUsed())
                    .as("round %d: doomed-msg-ch.bin credited once with no deadlock", round)
                    .isEqualTo(1000);
        }
    }

    @Test
    void channelDestroyRacingUploadNeverLeavesUncreditedBytes() throws Exception {
        var alice = newUser("destroy-up-a");
        var keeperRoom = newChannel(alice);
        uploadChannel(keeperRoom, alice, "keep-up.bin", 1000);

        var adminAuth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "root", "n/a",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));

        // 8 rounds + 1 keeper = 9 channels created by alice (below the 10/hour channel-create cap).
        for (int round = 0; round < 8; round++) {
            var doomedRoom = newChannel(alice);
            var barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var uploadFuture = pool.submit(() -> {
                    barrier.await();
                    return uploadChannel(doomedRoom, alice, "raced-upload.bin", 512);
                });
                var destroyFuture = pool.submit(() -> {
                    barrier.await();
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .setAuthentication(adminAuth);
                    try {
                        channels.destroy(doomedRoom, alice);
                        return Boolean.TRUE;
                    } finally {
                        org.springframework.security.core.context.SecurityContextHolder.clearContext();
                    }
                });
                // Upload either commits before destroy (then destroy credits it) or fails on FK/access
                // after destroy commits (rolling back its quota charge). Destroy must always succeed.
                try {
                    uploadFuture.get();
                } catch (ExecutionException expectedIfDestroyWon) {
                    // Acceptable: channel vanished before or during upload transaction.
                }
                destroyFuture.get();
            } finally {
                pool.shutdownNow();
            }

            assertThat(quotas.usageFor(alice).bytesUsed())
                    .as("round %d: upload racing destroy leaves zero permanent charge", round)
                    .isEqualTo(1000);
        }
    }

    /** Run two different operations at once; each may succeed or find its target already gone. */
    private void raceDifferent(Callable<?> first, Callable<?> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (var op : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return op.call();
                }));
            }
            for (var f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof ResourceNotFoundException)) {
                        fail("Unexpected failure during a cross-path delete race", e.getCause());
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private record RaceOutcome(int succeeded, int notFound) {}

    private RaceOutcome raceDeletes(Callable<?> op) throws Exception {
        var barrier = new CyclicBarrier(THREADS);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        int succeeded = 0;
        int notFound = 0;
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return op.call();
                }));
            }
            for (var f : futures) {
                try {
                    f.get();
                    succeeded++;
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof ResourceNotFoundException) {
                        notFound++;
                    } else {
                        fail("Unexpected failure during concurrent delete race", e.getCause());
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new RaceOutcome(succeeded, notFound);
    }

    private ai.intellistream.chat.domain.Attachment uploadChannel(
            Channel room, User uploader, String filename, int bytes) throws IOException {
        return attachments.upload(room, uploader, filename, "application/octet-stream",
                bytes, AttachmentBytes.NO_PER_FILE_CAP, "", new ByteArrayInputStream(new byte[bytes]));
    }

    private ai.intellistream.chat.domain.ConversationAttachment uploadConversation(
            ai.intellistream.chat.domain.Conversation dm, User uploader, String filename, int bytes)
            throws IOException {
        return conversationAttachments.upload(dm, uploader, filename, "application/octet-stream",
                bytes, AttachmentBytes.NO_PER_FILE_CAP, "", new ByteArrayInputStream(new byte[bytes]));
    }

    private Channel newChannel(User creator) {
        return channels.create("race-del-" + SEQ.incrementAndGet(), null, ChannelType.PUBLIC, creator);
    }

    private User newUser(String prefix) {
        var i = SEQ.incrementAndGet();
        return users.save(new User("kc-delrace-" + prefix + i, prefix + "-dr-" + i,
                prefix + i + "@example.com", prefix + " " + i));
    }
}
