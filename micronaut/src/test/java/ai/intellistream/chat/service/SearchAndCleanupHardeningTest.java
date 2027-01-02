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

package ai.intellistream.chat.service;

import ai.intellistream.chat.cleanup.CleanupProperties;
import ai.intellistream.chat.cleanup.CleanupTasks;
import ai.intellistream.chat.linkpreview.LinkPreviewService;
import ai.intellistream.chat.repository.AppSettingsRepository;
import ai.intellistream.chat.repository.AttachmentRepository;
import ai.intellistream.chat.repository.ConversationAttachmentRepository;
import ai.intellistream.chat.repository.ConversationMessageRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.search.MessageIndexService;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.TransactionCallback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit regression tests for search query-parser hardening ({@link SearchService} +
 * {@link MessageIndexService}) and {@link CleanupTasks} directory traversal guards.
 */
class SearchAndCleanupHardeningTest {

    @Test
    void searchServiceAndLuceneBlockFieldInjectionFuzzyAndRangeQueriesWhilePreservingPhrases(@TempDir Path tempDir) {
        // 1. SearchService.parsed escapes unquoted colons even after "" or \" while preserving quoted phrases
        var pDoubleQuote = SearchService.parsed("\"\"author:alice");
        assertThat(pDoubleQuote).isNotNull();
        assertThat(pDoubleQuote.body()).contains("author\\:alice");

        var pEscapedQuote = SearchService.parsed("\\\"author:alice~1\\\"");
        assertThat(pEscapedQuote).isNotNull();
        assertThat(pEscapedQuote.body()).contains("author\\:alice~1");

        var pFuzzyField = SearchService.parsed("author:alice~1");
        assertThat(pFuzzyField).isNotNull();
        assertThat(pFuzzyField.body()).contains("author\\:alice~1");

        var pQuotedUrl = SearchService.parsed("\"http://example.test/docs\"");
        assertThat(pQuotedUrl).isNotNull();
        assertThat(pQuotedUrl.body()).isEqualTo("\"http://example.test/docs\"");

        var pNormalPhrase = SearchService.parsed("\"hello world\"");
        assertThat(pNormalPhrase).isNotNull();
        assertThat(pNormalPhrase.body()).isEqualTo("\"hello world\"");

        // 2. Real Lucene index defense-in-depth (FuzzyTermQueryParser directly blocks internal fields & ranges)
        var index = new MessageIndexService(tempDir.resolve("lucene").toString(), false);
        index.index(101L, 1L, 10L, "alice",
                "hello world check http://example.test/docs today", List.of("design-spec.pdf"));
        index.index(102L, 1L, 10L, "bob",
                "unrelated zeta message", List.of());
        index.flushNow();

        // Direct internal-field queries, fuzzy internal-field queries, slop internal-field queries,
        // and range queries MUST return 0 hits (cannot target `author` or perform range scans).
        for (String blocked : List.of(
                "author:alice",
                "author:alice~1",
                "author:\"alice\"~2",
                "id:101",
                "[a TO z]",
                "body:[a TO z]")) {
            var page = index.searchInChannelPage(1L, 10L, blocked, Set.of(), Set.of(), 0, 20);
            assertThat(page.hits())
                    .as("Lucene parser must block or yield 0 hits for '%s'", blocked)
                    .isEmpty();
        }

        // Crafted inputs routed through SearchService.parsed also cannot match via author field
        for (String crafted : List.of("\"\"author:alice", "\\\"author:alice~1\\\"", "author:alice~1", "[a TO z]")) {
            var parsed = SearchService.parsed(crafted);
            assertThat(parsed).as("Expected SearchService.parsed('%s') to return non-null", crafted).isNotNull();
            var page = index.searchInChannelPage(1L, 10L, parsed.body(), parsed.authors(), parsed.mentions(), 0, 20);
            assertThat(page.hits())
                    .as("Crafted query '%s' must not match alice's doc via author field", crafted)
                    .isEmpty();
        }

        // Normal phrase search and URL phrase search still match Alice's message accurately
        var phraseHits = index.searchInChannelPage(1L, 10L, pNormalPhrase.body(), Set.of(), Set.of(), 0, 20);
        assertThat(phraseHits.hits()).extracting(MessageIndexService.Hit::id).containsExactly(101L);

        var urlHits = index.searchInChannelPage(1L, 10L, pQuotedUrl.body(), Set.of(), Set.of(), 0, 20);
        assertThat(urlHits.hits()).extracting(MessageIndexService.Hit::id).containsExactly(101L);

        // Explicit allowed fields (`body:` and `filename:`) continue to work
        var allowedFieldHits = index.searchInChannelPage(1L, 10L, "filename:design", Set.of(), Set.of(), 0, 20);
        assertThat(allowedFieldHits.hits()).extracting(MessageIndexService.Hit::id).containsExactly(101L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void cleanupTasksSweepDirSkipsNonNumericSubdirsAndDeletesOldOrphansInRootAndNumericTenantDirs(
            @TempDir Path tempDir) throws Exception {
        Path attRoot = tempDir.resolve("attachments");
        Files.createDirectories(attRoot);

        FileTime oldTime = FileTime.from(Instant.now().minus(Duration.ofHours(48)));
        FileTime freshTime = FileTime.from(Instant.now().minus(Duration.ofMinutes(5)));

        // Root legacy flat files
        Path rootLive = createFile(attRoot.resolve("root-live.bin"), oldTime);
        Path rootOrphanOld = createFile(attRoot.resolve("root-orphan.bin"), oldTime);
        Path rootOrphanFresh = createFile(attRoot.resolve("root-fresh.bin"), freshTime);

        // Valid numeric tenant subdirectories (1/ and 42/)
        Path t1Live = createFile(attRoot.resolve("1/t1-live.bin"), oldTime);
        Path t1OrphanOld = createFile(attRoot.resolve("1/t1-orphan.bin"), oldTime);
        Path t42OrphanOld = createFile(attRoot.resolve("42/t42-orphan.bin"), oldTime);

        // Non-numeric / invalid subdirectories that MUST NEVER be swept
        Path lostAndFound = createFile(attRoot.resolve("lost+found/fsck-node.bin"), oldTime);
        Path zeroDir = createFile(attRoot.resolve("0/zero-orphan.bin"), oldTime);
        Path backupDir = createFile(attRoot.resolve("backups/archive.tar"), oldTime);

        var props = new CleanupProperties();
        props.setEnabled(true);
        props.setDryRun(false);
        props.setGrace(Duration.ofHours(1));

        var attService = mock(AttachmentService.class);
        when(attService.storageRoot()).thenReturn(attRoot);
        var avatarService = mock(AvatarService.class);
        when(avatarService.storageRoot()).thenReturn(tempDir.resolve("nonexistent-avatars"));
        var linkPreviews = mock(LinkPreviewService.class);
        when(linkPreviews.storageRoot()).thenReturn(tempDir.resolve("nonexistent-previews"));

        var attRepo = mock(AttachmentRepository.class);
        when(attRepo.findAllLiveStorageKeys()).thenReturn(List.of("root-live.bin", "1/t1-live.bin"));
        var convAttRepo = mock(ConversationAttachmentRepository.class);
        when(convAttRepo.findAllLiveStorageKeys()).thenReturn(List.of());

        SynchronousTransactionManager<Connection> txManager = mock(SynchronousTransactionManager.class);
        when(txManager.executeWrite(any())).thenAnswer(inv -> {
            TransactionCallback<Connection, Object> cb = inv.getArgument(0);
            return cb.call(null);
        });

        var tasks = new CleanupTasks(
                props,
                attService,
                avatarService,
                attRepo,
                convAttRepo,
                mock(UserRepository.class),
                mock(AppSettingsRepository.class),
                mock(MessageRepository.class),
                mock(ConversationMessageRepository.class),
                mock(MessageIndexService.class),
                linkPreviews,
                txManager,
                tempDir.resolve("nonexistent-branding").toString());

        tasks.sweepOrphanFiles();

        // Old orphans in root and numeric tenant dirs deleted
        assertThat(rootOrphanOld).doesNotExist();
        assertThat(t1OrphanOld).doesNotExist();
        assertThat(t42OrphanOld).doesNotExist();

        // Live files, fresh files within grace period, and ALL non-numeric subdirs preserved!
        assertThat(rootLive).exists();
        assertThat(rootOrphanFresh).exists();
        assertThat(t1Live).exists();
        assertThat(lostAndFound).exists();
        assertThat(zeroDir).exists();
        assertThat(backupDir).exists();
    }

    @Test
    @SuppressWarnings("unchecked")
    void channelServiceRequireByIdForMessagingUsesPrimaryWriteTransactionOnCacheMiss() {
        var channelRepo = mock(ai.intellistream.chat.repository.ChannelRepository.class);
        var channel = new ai.intellistream.chat.domain.Channel(
                77L, 1L, "ops", "ops", null, ai.intellistream.chat.domain.ChannelType.PUBLIC,
                1L, Instant.now(), null, null, null);
        when(channelRepo.findById(77L)).thenReturn(java.util.Optional.of(channel));

        SynchronousTransactionManager<Connection> txManager = mock(SynchronousTransactionManager.class);
        when(txManager.executeWrite(any())).thenAnswer(inv -> {
            TransactionCallback<Connection, Object> cb = inv.getArgument(0);
            return cb.call(null);
        });

        var svc = new ChannelService(
                channelRepo,
                mock(ai.intellistream.chat.repository.ChannelMemberRepository.class),
                mock(MessageRepository.class),
                mock(AttachmentRepository.class),
                new ChannelAccessCache(60L, 1000),
                mock(AppSettingsService.class),
                new ai.intellistream.chat.security.RateLimiter(false),
                mock(ai.intellistream.chat.ws.WsHub.class),
                null,
                null,
                txManager);

        assertThat(svc.requireByIdForMessaging(77L)).isEqualTo(channel);
        org.mockito.Mockito.verify(txManager).executeWrite(any());
        org.mockito.Mockito.verify(txManager, org.mockito.Mockito.never()).executeRead(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void conversationServiceRequireByIdCachedUsesPrimaryWriteTransactionOnCacheMiss() {
        var convRepo = mock(ai.intellistream.chat.repository.ConversationRepository.class);
        var conv = new ai.intellistream.chat.domain.Conversation(
                88L, 1L, ai.intellistream.chat.domain.ConversationType.DIRECT,
                "1:2", null, 1L, Instant.now());
        when(convRepo.findById(88L)).thenReturn(java.util.Optional.of(conv));

        SynchronousTransactionManager<Connection> txManager = mock(SynchronousTransactionManager.class);
        when(txManager.executeWrite(any())).thenAnswer(inv -> {
            TransactionCallback<Connection, Object> cb = inv.getArgument(0);
            return cb.call(null);
        });

        var svc = new ConversationService(
                convRepo,
                mock(ai.intellistream.chat.repository.ConversationMemberRepository.class),
                mock(ai.intellistream.chat.repository.ConversationMessageRepository.class),
                mock(ConversationAttachmentRepository.class),
                mock(ai.intellistream.chat.repository.ConversationReactionRepository.class),
                mock(ai.intellistream.chat.ws.WsHub.class),
                null,
                null,
                txManager);

        assertThat(svc.requireByIdCached(88L)).isEqualTo(conv);
        // Second call within TTL hits in-memory cache without another DB lookup.
        assertThat(svc.requireByIdCached(88L)).isEqualTo(conv);
        org.mockito.Mockito.verify(txManager, org.mockito.Mockito.times(1)).executeWrite(any());
        org.mockito.Mockito.verify(txManager, org.mockito.Mockito.never()).executeRead(any());
    }

    private static Path createFile(Path path, FileTime mtime) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, "data");
        Files.setLastModifiedTime(path, mtime);
        return path;
    }
}
