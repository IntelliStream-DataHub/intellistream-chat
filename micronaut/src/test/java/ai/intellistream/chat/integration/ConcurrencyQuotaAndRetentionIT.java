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

import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.MessageModerationService;
import ai.intellistream.chat.moderation.RetentionPurgeScheduler;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.UserService;
import io.micronaut.context.ApplicationContext;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.transaction.SynchronousTransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency, storage-quota accounting, first-login race, and moderation retention-purge tests
 * against real PostgreSQL 18.
 */
@Testcontainers
class ConcurrencyQuotaAndRetentionIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:19-alpine")
            .withDatabaseName("ichat_concurrency")
            .withUsername("ichat")
            .withPassword("ichat");

    @Test
    @SuppressWarnings("unchecked")
    void concurrentDeletesFirstLoginRacesAndRetentionPurgePreserveExactAccounting(@TempDir Path tempDir)
            throws Exception {
        try (ApplicationContext ctx = ApplicationContext.run(Map.ofEntries(
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.enabled", false),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                Map.entry("ichat.search.async-indexing", false),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                Map.entry("ichat.link-previews.enabled", false),
                Map.entry("ichat.cleanup.enabled", false),
                Map.entry("ichat.moderation.purge-enabled", false),
                Map.entry("ichat.mail.scheduler-enabled", false),
                Map.entry("ichat.write-behind.enabled", false)))) {

            var userService = ctx.getBean(UserService.class);
            var channelService = ctx.getBean(ChannelService.class);
            var messageService = ctx.getBean(MessageService.class);
            var attachmentService = ctx.getBean(AttachmentService.class);
            var quotaService = ctx.getBean(StorageQuotaService.class);
            var moderationService = ctx.getBean(MessageModerationService.class);
            var purgeScheduler = ctx.getBean(RetentionPurgeScheduler.class);
            var messageRepo = ctx.getBean(MessageRepository.class);
            var attachmentRepo = ctx.getBean(AttachmentRepository.class);
            var txManager = (SynchronousTransactionManager<Connection>) ctx.getBean(SynchronousTransactionManager.class);
            var jdbc = ctx.getBean(JdbcOperations.class);

            // 1. Concurrent same-subject first-login upsert race (8 threads -> 1 row, zero failures)
            long t = Tenant.DEFAULT_TENANT_ID;
            try (var pool = Executors.newFixedThreadPool(8)) {
                var gate = new CountDownLatch(1);
                List<Future<User>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    futures.add(pool.submit(() -> {
                        gate.await();
                        return userService.upsert(t, new UserService.ClaimView(
                                "race-same-sub", "sameuser", "same@example.test", true, "Same User", false));
                    }));
                }
                gate.countDown();
                var ids = new HashSet<Long>();
                for (var f : futures) {
                    ids.add(f.get().id());
                }
                assertThat(ids).hasSize(1);
            }

            // 2. Concurrent distinct-subject handle collision race (8 distinct subjects claiming "racer")
            //    followed by a concurrent second-login re-upsert wave proving every handle stays stable
            //    (no rename, no duplicate-key failure, including hash-suffixed handles).
            Map<String, User> firstLoginBySub = new java.util.concurrent.ConcurrentHashMap<>();
            try (var pool = Executors.newFixedThreadPool(8)) {
                var gate = new CountDownLatch(1);
                List<Future<User>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    int idx = i;
                    futures.add(pool.submit(() -> {
                        gate.await();
                        return userService.upsert(t, new UserService.ClaimView(
                                "race-sub-" + idx + "abcdef", "racer", "racer" + idx + "@example.test",
                                true, "Racer " + idx, false));
                    }));
                }
                gate.countDown();
                var handles = new HashSet<String>();
                for (var f : futures) {
                    User u = f.get();
                    handles.add(u.username());
                    firstLoginBySub.put(u.subject(), u);
                }
                assertThat(handles).hasSize(8);
                assertThat(handles).contains("racer");

                // Seed an explicit hash-suffixed collision handle so the hash-stability path is
                // always exercised regardless of thread scheduling during the 8-way race above.
                txManager.executeWrite(status -> jdbc.prepareStatement(
                        "INSERT INTO users (tenant_id, subject, username, email, email_verified, display_name, admin, created_at) "
                                + "VALUES (?, ?, ?, ?, true, ?, false, ?)",
                        ps -> {
                            ps.setLong(1, t);
                            ps.setString(2, "race-sub-hash-seed");
                            ps.setString(3, "racer-7f3a2b");
                            ps.setString(4, "racerhash@example.test");
                            ps.setString(5, "Racer Hash");
                            ps.setTimestamp(6, Timestamp.from(Instant.now()));
                            ps.executeUpdate();
                            return null;
                        }));
                User hashSeeded = userService.requireByUsername(t, "racer-7f3a2b");
                firstLoginBySub.put(hashSeeded.subject(), hashSeeded);

                // Second concurrent upsert across all 9 racers (8 raced + 1 hash-seeded):
                // every user must keep its exact id and username with zero collisions.
                var secondGate = new CountDownLatch(1);
                List<Future<User>> secondFutures = new ArrayList<>();
                for (var entry : firstLoginBySub.entrySet()) {
                    User initial = entry.getValue();
                    secondFutures.add(pool.submit(() -> {
                        secondGate.await();
                        return userService.upsert(t, new UserService.ClaimView(
                                initial.subject(), "racer", initial.email(),
                                true, initial.displayName() + " v2", false));
                    }));
                }
                secondGate.countDown();
                for (var f : secondFutures) {
                    User again = f.get();
                    User initial = firstLoginBySub.get(again.subject());
                    assertThat(again.id()).isEqualTo(initial.id());
                    assertThat(again.username()).isEqualTo(initial.username());
                }
            }

            // 3. Concurrent delete accounting: 8 threads deleting the same message credit quota ONCE
            User uploader = userService.upsert(t, new UserService.ClaimView(
                    "quota-sub-1", "quotauser", "quota@example.test", true, "Quota User", false));
            User admin = userService.upsert(t, new UserService.ClaimView(
                    "quota-admin-1", "quotaadmin", "qadmin@example.test", true, "Quota Admin", true));
            var ch = channelService.create("Quota Room", "Test", ChannelType.PUBLIC, uploader, false);

            byte[] payload4k = new byte[4096];
            var uploaded = attachmentService.upload(
                    ch, uploader, "big.bin", "application/octet-stream", payload4k.length, 1024 * 1024,
                    "attached", new ByteArrayInputStream(payload4k));
            Path diskFile1 = attachmentService.resolve(uploaded.attachment());
            assertThat(Files.exists(diskFile1)).isTrue();
            assertThat(quotaService.usageFor(uploader).bytesUsed()).isEqualTo(4096L);

            try (var pool = Executors.newFixedThreadPool(8)) {
                var gate = new CountDownLatch(1);
                List<Future<Boolean>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    futures.add(pool.submit((Callable<Boolean>) () -> {
                        gate.await();
                        try {
                            messageService.delete(uploaded.message().id(), uploader);
                            return true;
                        } catch (ResourceNotFoundException alreadyDeleted) {
                            return false;
                        }
                    }));
                }
                gate.countDown();
                int succeeded = 0;
                for (var f : futures) {
                    if (f.get()) succeeded++;
                }
                assertThat(succeeded).isEqualTo(1);
            }
            assertThat(quotaService.usageFor(uploader).bytesUsed()).isZero();
            assertThat(Files.exists(diskFile1)).isFalse();

            // 4. Retention purge hard-deletes soft-deleted parent + child reply and releases attachment disk + quota
            byte[] parentBytes = new byte[2048];
            var parentUp = attachmentService.upload(
                    ch, uploader, "parent.bin", "application/octet-stream", parentBytes.length, 1024 * 1024,
                    "parent with file", new ByteArrayInputStream(parentBytes));
            Path parentDisk = attachmentService.resolve(parentUp.attachment());
            var reply = messageService.replyInThread(parentUp.message().id(), uploader, "child reply");
            assertThat(quotaService.usageFor(uploader).bytesUsed()).isEqualTo(2048L);

            moderationService.deleteOne(admin, parentUp.message().id());
            // Still recoverable until retention cutoff -> storage still held
            assertThat(quotaService.usageFor(uploader).bytesUsed()).isEqualTo(2048L);

            // Backdate deleted_at 60 days on parent ONLY while child reply is still LIVE:
            // retention purge must REFUSE to hard-delete a parent that still has live child replies.
            Instant sixtyDaysAgo = Instant.now().minus(60, ChronoUnit.DAYS);
            txManager.executeWrite(status -> jdbc.prepareStatement(
                    "UPDATE messages SET deleted_at = ? WHERE id = ?",
                    ps -> {
                        ps.setTimestamp(1, Timestamp.from(sixtyDaysAgo));
                        ps.setLong(2, parentUp.message().id());
                        ps.executeUpdate();
                        return null;
                    }));

            assertThat(purgeScheduler.purgeDeletedBefore(Instant.now().minus(30, ChronoUnit.DAYS))).isZero();
            assertThat(messageRepo.findById(parentUp.message().id())).isPresent();
            assertThat(Files.exists(parentDisk)).isTrue();
            assertThat(quotaService.usageFor(uploader).bytesUsed()).isEqualTo(2048L);

            // Once the child reply is ALSO soft-deleted, purge hard-deletes both parent & child
            // and reclaims the disk file + storage quota.
            moderationService.deleteOne(admin, reply.id());
            txManager.executeWrite(status -> jdbc.prepareStatement(
                    "UPDATE messages SET deleted_at = ? WHERE id = ?",
                    ps -> {
                        ps.setTimestamp(1, Timestamp.from(sixtyDaysAgo));
                        ps.setLong(2, reply.id());
                        ps.executeUpdate();
                        return null;
                    }));

            int purged = purgeScheduler.purgeDeletedBefore(Instant.now().minus(30, ChronoUnit.DAYS));
            assertThat(purged).isGreaterThanOrEqualTo(1);
            assertThat(messageRepo.findById(parentUp.message().id())).isEmpty();
            assertThat(messageRepo.findById(reply.id())).isEmpty();
            assertThat(attachmentRepo.findById(parentUp.attachment().id())).isEmpty();
            assertThat(Files.exists(parentDisk)).isFalse();
            assertThat(quotaService.usageFor(uploader).bytesUsed()).isZero();
        }
    }
}
