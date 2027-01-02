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

package ai.intellistream.chat.search;

import ai.intellistream.chat.repository.MessageFilenameRow;
import ai.intellistream.chat.repository.MessageIndexRow;
import io.micronaut.context.annotation.Value;
import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.core.LowerCaseFilter;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.util.CharTokenizer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.TieredMergePolicy;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.FuzzyQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.search.highlight.Highlighter;
import org.apache.lucene.search.highlight.InvalidTokenOffsetsException;
import org.apache.lucene.search.highlight.NullFragmenter;
import org.apache.lucene.search.highlight.QueryScorer;
import org.apache.lucene.search.highlight.SimpleHTMLEncoder;
import org.apache.lucene.search.highlight.SimpleHTMLFormatter;
import org.apache.lucene.search.highlight.SimpleSpanFragmenter;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Embedded Apache Lucene 10.5 full-text index over channel messages and conversation messages
 * (schema version 4: per-document {@code tenant_id} {@link LongPoint} + {@link StoredField},
 * forcing a one-time rebuild from Postgres when upgrading a single-tenant v3 index).
 *
 * <p><strong>Multi-tenant security invariant:</strong> Every public search method MUST attach a
 * mandatory {@code LongPoint.newExactQuery(F_TENANT, tenantId)} {@link BooleanClause.Occur#FILTER}
 * clause alongside room-ACL {@code FILTER} clauses so user-supplied query syntax can never escape
 * tenant or room boundaries. {@link FuzzyTermQueryParser} additionally disables wildcards, prefixes,
 * regexes, range queries, and explicit targeting of internal fields outside {@code body}/{@code filename}.
 */
@Singleton
public class MessageIndexService {

    private static final Logger log = LoggerFactory.getLogger(MessageIndexService.class);

    static final String F_ID = "id";
    static final String F_TENANT = "tenant_id";
    static final String F_CHANNEL = "channelId";
    static final String F_CONVERSATION = "conversationId";
    static final String F_BODY = "body";
    static final String F_AUTHOR = "author";
    static final String F_MENTION = "mentions";
    static final String F_KIND = "kind";
    static final String F_FILENAME = "filename";
    static final String K_CONVERSATION = "conversation";
    static final String CONVERSATION_KEY_PREFIX = "conv:";

    private static final String[] SEARCHED_FIELDS = {F_BODY, F_FILENAME};

    static final int SCHEMA_VERSION = 4;
    static final String COMMIT_KEY_SCHEMA = "ichat.index.schema";
    static final double DEFAULT_RAM_BUFFER_MB = 32;
    private static final SimpleHTMLFormatter HIGHLIGHT_FORMATTER = new SimpleHTMLFormatter("<mark>", "</mark>");
    private static final SimpleHTMLEncoder HIGHLIGHT_ENCODER = new SimpleHTMLEncoder();

    public static final int MAX_WINDOW = 1000;

    public enum Scope { CHANNEL, CONVERSATION }

    public record Hit(Scope scope, Long id) {}

    public record Page(List<Hit> hits, long totalHits, boolean totalIsLowerBound) {
        public static final Page EMPTY = new Page(List.of(), 0L, false);
    }

    static final Analyzer FILENAME_ANALYZER = new Analyzer() {
        @Override
        protected TokenStreamComponents createComponents(String fieldName) {
            var source = CharTokenizer.fromTokenCharPredicate(Character::isLetterOrDigit);
            return new TokenStreamComponents(source, new LowerCaseFilter(source));
        }

        @Override
        protected TokenStream normalize(String fieldName, TokenStream in) {
            return new LowerCaseFilter(in);
        }
    };

    private final FSDirectory directory;
    private final IndexWriter writer;
    private final SearcherManager searcherManager;
    private volatile int schemaVersion;
    private final Analyzer analyzer =
            new PerFieldAnalyzerWrapper(new StandardAnalyzer(), Map.of(F_FILENAME, FILENAME_ANALYZER));
    private final boolean async;
    private final AtomicBoolean pendingRefresh = new AtomicBoolean(false);
    private final AtomicBoolean pendingCommit = new AtomicBoolean(false);

    public MessageIndexService(String dir, boolean async) {
        this(dir, async, DEFAULT_RAM_BUFFER_MB);
    }

    @jakarta.inject.Inject
    public MessageIndexService(
            @Value("${ichat.search.lucene-dir:./data/lucene}") String dir,
            @Value("${ichat.search.async-indexing:true}") boolean async,
            @Value("${ichat.search.ram-buffer-mb:32}") double ramBufferMb) {
        double effectiveRamBufferMb = Math.max(4.0, ramBufferMb);
        this.async = async;
        var path = Path.of(dir);
        FSDirectory openedDir = null;
        IndexWriter openedWriter = null;
        try {
            Files.createDirectories(path);
            openedDir = FSDirectory.open(path);
            this.directory = openedDir;
            this.schemaVersion = readSchemaVersion(directory);
            var config = new IndexWriterConfig(analyzer);
            config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);
            config.setRAMBufferSizeMB(effectiveRamBufferMb);
            config.setMaxBufferedDocs(IndexWriterConfig.DISABLE_AUTO_FLUSH);
            if (config.getMergePolicy() instanceof TieredMergePolicy tiered) {
                tiered.setSegmentsPerTier(20);
                tiered.setMaxMergeAtOnce(20);
            }
            openedWriter = new IndexWriter(directory, config);
            this.writer = openedWriter;
            this.writer.setLiveCommitData(schemaData(schemaVersion));
            this.writer.commit();
            this.searcherManager = new SearcherManager(writer, true, true, null);
        } catch (IOException e) {
            if (openedWriter != null) {
                try { openedWriter.close(); } catch (IOException ignored) {}
            }
            if (openedDir != null) {
                try { openedDir.close(); } catch (IOException ignored) {}
            }
            throw new UncheckedIOException("Failed to open Lucene index at " + path.toAbsolutePath(), e);
        }
    }

    private static Iterable<Map.Entry<String, String>> schemaData(int version) {
        return Map.of(COMMIT_KEY_SCHEMA, Integer.toString(version)).entrySet();
    }

    private static int readSchemaVersion(FSDirectory directory) {
        try {
            if (!DirectoryReader.indexExists(directory)) return 0;
            var data = SegmentInfos.readLatestCommit(directory).getUserData();
            var raw = data == null ? null : data.get(COMMIT_KEY_SCHEMA);
            return raw == null ? 0 : Integer.parseInt(raw);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the Lucene schema stamp; treating the index as out of date", e);
            return 0;
        }
    }

    public boolean schemaOutdated() {
        return schemaVersion < SCHEMA_VERSION;
    }

    public void markSchemaCurrent() {
        try {
            writer.setLiveCommitData(schemaData(SCHEMA_VERSION));
            writer.commit();
            schemaVersion = SCHEMA_VERSION;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to stamp the Lucene index schema version", e);
        }
    }

    public void index(Long messageId, long tenantId, Long channelId, String author, String body,
                      Collection<String> filenames) {
        try {
            writer.updateDocument(new Term(F_ID, messageId.toString()),
                    toDoc(new IndexedMessage(messageId, tenantId, channelId, author, body, List.copyOf(filenames))));
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to index message " + messageId, e);
        }
    }

    public void indexNew(Collection<IndexedMessage> rows) {
        if (rows.isEmpty()) return;
        try {
            for (var row : rows) {
                writer.addDocument(toDoc(row));
            }
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to index " + rows.size() + " new message(s)", e);
        }
    }

    public void reindex(Collection<IndexedMessage> rows) {
        if (rows.isEmpty()) return;
        try {
            for (var row : rows) {
                writer.updateDocument(new Term(F_ID, row.id().toString()), toDoc(row));
            }
            writer.commit();
            searcherManager.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to reindex batch", e);
        }
    }

    public void indexNewConversationMessage(Long messageId, long tenantId, Long conversationId, String author,
                                            String body, Collection<String> filenames) {
        try {
            writer.addDocument(toConversationDoc(new IndexedConversationMessage(messageId, tenantId, conversationId,
                    author, body, List.copyOf(filenames))));
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to index new conversation message " + messageId, e);
        }
    }

    public void indexConversationMessage(Long messageId, long tenantId, Long conversationId, String author,
                                         String body, Collection<String> filenames) {
        try {
            writer.updateDocument(conversationTerm(messageId),
                    toConversationDoc(new IndexedConversationMessage(messageId, tenantId, conversationId,
                            author, body, List.copyOf(filenames))));
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to index conversation message " + messageId, e);
        }
    }

    public void deleteConversationMessage(Long messageId) {
        try {
            writer.deleteDocuments(conversationTerm(messageId));
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete conversation message " + messageId, e);
        }
    }

    public void deleteAllConversationMessages(Collection<Long> messageIds) {
        if (messageIds.isEmpty()) return;
        var terms = messageIds.stream()
                .map(MessageIndexService::conversationTerm)
                .toArray(Term[]::new);
        try {
            writer.deleteDocuments(terms);
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete conversation messages from index", e);
        }
    }

    public void reindexConversations(Collection<IndexedConversationMessage> rows) {
        if (rows.isEmpty()) return;
        try {
            for (var row : rows) {
                writer.updateDocument(conversationTerm(row.id()), toConversationDoc(row));
            }
            writer.commit();
            searcherManager.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to reindex conversation batch", e);
        }
    }

    public void delete(Long messageId) {
        try {
            writer.deleteDocuments(new Term(F_ID, messageId.toString()));
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete message " + messageId, e);
        }
    }

    public void deleteAll(Collection<Long> messageIds) {
        if (messageIds.isEmpty()) return;
        var terms = messageIds.stream()
                .map(id -> new Term(F_ID, id.toString()))
                .toArray(Term[]::new);
        try {
            writer.deleteDocuments(terms);
            afterWrite();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete messages from index", e);
        }
    }

    public Page searchInChannelPage(long tenantId, Long channelId, @Nullable String query,
                                    Collection<String> authors, Collection<String> mentions,
                                    int offset, int limit) {
        var main = mainQuery(query, authors, mentions);
        if (main == null) return Page.EMPTY;
        var scoped = new BooleanQuery.Builder()
                .add(main, BooleanClause.Occur.MUST)
                .add(LongPoint.newExactQuery(F_TENANT, tenantId), BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(F_CHANNEL, channelId.toString())), BooleanClause.Occur.FILTER)
                .build();
        return runSearch(scoped, offset, limit);
    }

    public Page searchInConversationPage(long tenantId, Long conversationId, @Nullable String query,
                                         Collection<String> authors, Collection<String> mentions,
                                         int offset, int limit) {
        var main = mainQuery(query, authors, mentions);
        if (main == null) return Page.EMPTY;
        var scoped = new BooleanQuery.Builder()
                .add(main, BooleanClause.Occur.MUST)
                .add(LongPoint.newExactQuery(F_TENANT, tenantId), BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(F_CONVERSATION, conversationId.toString())), BooleanClause.Occur.FILTER)
                .build();
        return runSearch(scoped, offset, limit);
    }

    public Page searchAccessiblePage(long tenantId, Collection<Long> channelIds, Collection<Long> conversationIds,
                                     @Nullable String query, Collection<String> authors,
                                     Collection<String> mentions, int offset, int limit) {
        if (channelIds.isEmpty() && conversationIds.isEmpty()) return Page.EMPTY;
        var main = mainQuery(query, authors, mentions);
        if (main == null) return Page.EMPTY;
        var acl = new BooleanQuery.Builder();
        if (!channelIds.isEmpty()) {
            acl.add(termsIn(F_CHANNEL, channelIds), BooleanClause.Occur.SHOULD);
        }
        if (!conversationIds.isEmpty()) {
            acl.add(termsIn(F_CONVERSATION, conversationIds), BooleanClause.Occur.SHOULD);
        }
        acl.setMinimumNumberShouldMatch(1);
        var scoped = new BooleanQuery.Builder()
                .add(main, BooleanClause.Occur.MUST)
                .add(LongPoint.newExactQuery(F_TENANT, tenantId), BooleanClause.Occur.FILTER)
                .add(acl.build(), BooleanClause.Occur.FILTER)
                .build();
        return runSearch(scoped, offset, limit);
    }

    public Page searchEverywherePage(long tenantId, @Nullable String query, Collection<String> authors,
                                     Collection<String> mentions, int offset, int limit) {
        var main = mainQuery(query, authors, mentions);
        if (main == null) return Page.EMPTY;
        var channelsOnly = new BooleanQuery.Builder()
                .add(main, BooleanClause.Occur.MUST)
                .add(LongPoint.newExactQuery(F_TENANT, tenantId), BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(F_KIND, K_CONVERSATION)), BooleanClause.Occur.MUST_NOT)
                .build();
        return runSearch(channelsOnly, offset, limit);
    }

    public Set<Long> allIndexedIds() {
        return allIndexedIds(Scope.CHANNEL);
    }

    public Set<Long> allIndexedConversationIds() {
        return allIndexedIds(Scope.CONVERSATION);
    }

    public boolean isEmpty() {
        try {
            searcherManager.maybeRefreshBlocking();
            var searcher = searcherManager.acquire();
            try {
                return searcher.getIndexReader().numDocs() == 0;
            } finally {
                searcherManager.release(searcher);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to inspect Lucene index", e);
        }
    }

    public void rebuild(Iterable<IndexedMessage> rows) {
        try {
            writer.deleteAll();
            for (var row : rows) {
                writer.updateDocument(new Term(F_ID, row.id().toString()), toDoc(row));
            }
            writer.commit();
            searcherManager.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to rebuild Lucene index", e);
        }
    }

    /** Force an immediate visibility refresh (useful for tests or synchronous callers). */
    public void flushNow() {
        try {
            pendingRefresh.set(false);
            pendingCommit.set(false);
            writer.commit();
            searcherManager.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to flush Lucene index", e);
        }
    }

    @Scheduled(fixedDelay = "${ichat.search.flush-interval-ms:500}ms")
    void maintain() {
        try {
            if (pendingRefresh.compareAndSet(true, false)) {
                if (!searcherManager.maybeRefresh()) {
                    pendingRefresh.set(true);
                }
            }
        } catch (IOException e) {
            pendingRefresh.set(true);
            log.warn("Deferred Lucene refresh failed; will retry", e);
        }
    }

    @Scheduled(fixedDelay = "${ichat.search.commit-interval-ms:30000}ms")
    void commitPending() {
        if (!pendingCommit.compareAndSet(true, false)) return;
        try {
            writer.commit();
        } catch (IOException e) {
            pendingCommit.set(true);
            log.warn("Deferred Lucene commit failed; will retry", e);
        }
    }

    @PreDestroy
    void close() {
        try {
            if (pendingRefresh.getAndSet(false)) searcherManager.maybeRefresh();
            if (pendingCommit.getAndSet(false)) writer.commit();
        } catch (IOException e) {
            log.warn("Final Lucene flush/commit on shutdown failed", e);
        }
        try {
            searcherManager.close();
        } catch (IOException e) {
            log.warn("Error closing SearcherManager", e);
        }
        try {
            writer.close();
        } catch (IOException e) {
            log.warn("Error closing IndexWriter", e);
        }
        try {
            directory.close();
        } catch (IOException e) {
            log.warn("Error closing Directory", e);
        }
        try {
            analyzer.close();
        } catch (RuntimeException e) {
            log.warn("Error closing Analyzer", e);
        }
    }

    public HighlightSession startHighlight(@Nullable String query) {
        return new HighlightSession(parse(query));
    }

    public final class HighlightSession {
        private final @Nullable Query parsed;

        HighlightSession(@Nullable Query parsed) {
            this.parsed = parsed;
        }

        public @Nullable String highlightBody(@Nullable String body, int maxLen) {
            return highlightWithQuery(parsed, body, maxLen);
        }

        public @Nullable String highlightFilename(@Nullable String filename) {
            return highlightFilenameWithQuery(parsed, filename);
        }
    }

    public @Nullable String highlight(@Nullable String query, @Nullable String body, int maxLen) {
        if (body == null || body.isBlank()) return null;
        return highlightWithQuery(parse(query), body, maxLen);
    }

    public @Nullable String highlightFilename(@Nullable String query, @Nullable String filename) {
        if (filename == null || filename.isBlank()) return null;
        return highlightFilenameWithQuery(parse(query), filename);
    }

    private @Nullable String highlightWithQuery(@Nullable Query q, @Nullable String body, int maxLen) {
        if (q == null || body == null || body.isBlank()) return null;
        var scorer = new QueryScorer(q, F_BODY);
        var highlighter = new Highlighter(HIGHLIGHT_FORMATTER, HIGHLIGHT_ENCODER, scorer);
        highlighter.setTextFragmenter(new SimpleSpanFragmenter(scorer, Math.max(40, maxLen)));
        try (var stream = analyzer.tokenStream(F_BODY, new StringReader(body))) {
            return highlighter.getBestFragment(stream, body);
        } catch (IOException | InvalidTokenOffsetsException e) {
            return null;
        }
    }

    private @Nullable String highlightFilenameWithQuery(@Nullable Query q, @Nullable String filename) {
        if (q == null || filename == null || filename.isBlank()) return null;
        var highlighter = new Highlighter(HIGHLIGHT_FORMATTER, HIGHLIGHT_ENCODER, new QueryScorer(q, F_FILENAME));
        highlighter.setTextFragmenter(new NullFragmenter());
        try (var stream = analyzer.tokenStream(F_FILENAME, new StringReader(filename))) {
            return highlighter.getBestFragment(stream, filename);
        } catch (IOException | InvalidTokenOffsetsException e) {
            return null;
        }
    }

    private void afterWrite() throws IOException {
        if (async) {
            pendingRefresh.set(true);
            pendingCommit.set(true);
        } else {
            searcherManager.maybeRefreshBlocking();
            writer.commit();
        }
    }

    private Document toDoc(IndexedMessage row) {
        var doc = new Document();
        doc.add(new StringField(F_ID, row.id().toString(), Field.Store.YES));
        doc.add(new LongPoint(F_TENANT, row.tenantId()));
        doc.add(new StoredField(F_TENANT, row.tenantId()));
        doc.add(new StringField(F_CHANNEL, row.channelId().toString(), Field.Store.NO));
        doc.add(new StringField(F_AUTHOR, lowerTerm(row.author()), Field.Store.NO));
        addMentions(doc, row.body());
        addFilenames(doc, row.filenames());
        doc.add(new TextField(F_BODY, row.body() == null ? "" : row.body(), Field.Store.NO));
        return doc;
    }

    private Document toConversationDoc(IndexedConversationMessage row) {
        var doc = new Document();
        doc.add(new StringField(F_ID, conversationKey(row.id()), Field.Store.YES));
        doc.add(new LongPoint(F_TENANT, row.tenantId()));
        doc.add(new StoredField(F_TENANT, row.tenantId()));
        doc.add(new StringField(F_CONVERSATION, row.conversationId().toString(), Field.Store.NO));
        doc.add(new StringField(F_KIND, K_CONVERSATION, Field.Store.NO));
        doc.add(new StringField(F_AUTHOR, lowerTerm(row.author()), Field.Store.NO));
        addMentions(doc, row.body());
        addFilenames(doc, row.filenames());
        doc.add(new TextField(F_BODY, row.body() == null ? "" : row.body(), Field.Store.NO));
        return doc;
    }

    private static void addMentions(Document doc, @Nullable String body) {
        for (var handle : MentionTokens.in(body)) {
            doc.add(new StringField(F_MENTION, handle, Field.Store.NO));
        }
    }

    private static void addFilenames(Document doc, @Nullable Collection<String> filenames) {
        if (filenames == null) return;
        for (var filename : filenames) {
            if (filename != null && !filename.isBlank()) {
                doc.add(new TextField(F_FILENAME, filename, Field.Store.NO));
            }
        }
    }

    static String conversationKey(Long messageId) {
        return CONVERSATION_KEY_PREFIX + messageId;
    }

    private static Term conversationTerm(Long messageId) {
        return new Term(F_ID, conversationKey(messageId));
    }

    private static String lowerTerm(@Nullable String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static TermInSetQuery termsIn(String field, Collection<Long> values) {
        return new TermInSetQuery(field, values.stream().map(v -> new BytesRef(v.toString())).toList());
    }

    private @Nullable Query mainQuery(@Nullable String query, Collection<String> authors,
                                      Collection<String> mentions) {
        Query bodyQuery = parse(query);
        Query authorFilter = termsFilter(F_AUTHOR, authors);
        Query mentionFilter = termsFilter(F_MENTION, mentions);
        if (bodyQuery == null && authorFilter == null && mentionFilter == null) return null;
        if (authorFilter == null && mentionFilter == null) return bodyQuery;
        var builder = new BooleanQuery.Builder()
                .add(bodyQuery == null ? new MatchAllDocsQuery() : bodyQuery, BooleanClause.Occur.MUST);
        if (authorFilter != null) builder.add(authorFilter, BooleanClause.Occur.FILTER);
        if (mentionFilter != null) builder.add(mentionFilter, BooleanClause.Occur.FILTER);
        return builder.build();
    }

    private static @Nullable Query termsFilter(String field, @Nullable Collection<String> values) {
        if (values == null || values.isEmpty()) return null;
        var terms = values.stream()
                .map(MessageIndexService::lowerTerm)
                .filter(s -> !s.isEmpty())
                .distinct()
                .map(BytesRef::new)
                .toList();
        return terms.isEmpty() ? null : new TermInSetQuery(field, terms);
    }

    private Set<Long> allIndexedIds(Scope scope) {
        try {
            searcherManager.maybeRefreshBlocking();
            var searcher = searcherManager.acquire();
            try {
                var reader = searcher.getIndexReader();
                var ids = new HashSet<Long>(Math.max(16, reader.numDocs()));
                for (var leafCtx : reader.leaves()) {
                    var leaf = leafCtx.reader();
                    var terms = leaf.terms(F_ID);
                    if (terms == null) continue;
                    var liveDocs = leaf.getLiveDocs();
                    var te = terms.iterator();
                    PostingsEnum postings = null;
                    BytesRef term;
                    while ((term = te.next()) != null) {
                        var hit = parseKey(term.utf8ToString());
                        if (hit == null || hit.scope() != scope) continue;
                        if (liveDocs == null) {
                            ids.add(hit.id());
                        } else {
                            postings = te.postings(postings, PostingsEnum.NONE);
                            int docId;
                            while ((docId = postings.nextDoc()) != DocIdSetIterator.NO_MORE_DOCS) {
                                if (liveDocs.get(docId)) {
                                    ids.add(hit.id());
                                    break;
                                }
                            }
                        }
                    }
                }
                return ids;
            } finally {
                searcherManager.release(searcher);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to enumerate Lucene index ids", e);
        }
    }

    private @Nullable Query parse(@Nullable String query) {
        if (query == null) return null;
        var trimmed = query.trim();
        if (trimmed.length() < 2) return null;
        var parser = new FuzzyTermQueryParser(SEARCHED_FIELDS, analyzer);
        parser.setDefaultOperator(QueryParser.Operator.AND);
        try {
            return parser.parse(trimmed);
        } catch (ParseException e) {
            return null;
        }
    }

    /**
     * Restricted Lucene query parser enforcing the search trust boundary:
     * <ul>
     *   <li>Allows explicit {@code field:term} syntax ONLY for user-searchable fields
     *       ({@code body}, {@code filename}), rejecting internal fields ({@code id},
     *       {@code tenant_id}, {@code channelId}, {@code conversationId}, {@code kind},
     *       {@code author}, {@code mentions}).</li>
     *   <li>Disables wildcard, prefix, regexp, and range queries ({@code [a TO z]}) to prevent
     *       full term-dictionary CPU DoS scans.</li>
     * </ul>
     */
    private static final class FuzzyTermQueryParser extends MultiFieldQueryParser {
        FuzzyTermQueryParser(String[] fields, Analyzer analyzer) {
            super(fields, analyzer);
        }

        private static boolean isAllowedExplicitField(String field) {
            return F_BODY.equals(field) || F_FILENAME.equals(field);
        }

        @Override
        protected Query newTermQuery(Term term, float boost) {
            var text = term.text();
            if (text.length() < 3 || text.length() >= 32) {
                return super.newTermQuery(term, boost);
            }
            int edits = text.length() < 6 ? 1 : FuzzyQuery.defaultMaxEdits;
            var fq = new FuzzyQuery(term, edits);
            return boost == 1f ? fq : new BoostQuery(fq, boost);
        }

        @Override
        protected Query getFieldQuery(String field, String queryText, boolean quoted) throws ParseException {
            if (field != null) {
                if (!isAllowedExplicitField(field)) return null;
                return super.getFieldQuery(field, queryText, quoted);
            }
            var perField = new ArrayList<Query>(fields.length);
            for (var searched : fields) {
                var q = super.getFieldQuery(searched, queryText, quoted);
                if (q != null) perField.add(q);
            }
            if (perField.isEmpty()) return null;
            var disjunction = new BooleanQuery.Builder();
            for (var q : perField) {
                disjunction.add(q, BooleanClause.Occur.SHOULD);
            }
            return new BooleanQuery.Builder()
                    .add(disjunction.build(), BooleanClause.Occur.MUST)
                    .build();
        }

        @Override
        protected Query getFieldQuery(String field, String queryText, int slop) throws ParseException {
            if (field != null && !isAllowedExplicitField(field)) {
                return null;
            }
            return super.getFieldQuery(field, queryText, slop);
        }

        @Override
        protected Query getFuzzyQuery(String field, String termStr, float minSimilarity) throws ParseException {
            if (field != null && !isAllowedExplicitField(field)) {
                return null;
            }
            return super.getFuzzyQuery(field, termStr, minSimilarity);
        }

        @Override protected Query getWildcardQuery(String field, String termStr) { return null; }
        @Override protected Query getPrefixQuery(String field, String termStr)   { return null; }
        @Override protected Query getRegexpQuery(String field, String termStr)   { return null; }
        @Override protected Query getRangeQuery(String field, String part1, String part2,
                                                boolean startInclusive, boolean endInclusive) { return null; }
    }

    private Page runSearch(Query query, int offset, int limit) {
        if (offset < 0 || offset >= MAX_WINDOW) return Page.EMPTY;
        int from = offset;
        int size = Math.max(limit, 1);
        int window = (int) Math.min((long) from + size, MAX_WINDOW);
        if (from >= window) return Page.EMPTY;
        try {
            if (!async) {
                searcherManager.maybeRefreshBlocking();
            }
            IndexSearcher searcher = searcherManager.acquire();
            try {
                var top = searcher.search(query, window);
                var hits = new ArrayList<Hit>(Math.max(0, top.scoreDocs.length - from));
                var storedFields = searcher.storedFields();
                for (int i = from; i < top.scoreDocs.length; i++) {
                    var doc = storedFields.document(top.scoreDocs[i].doc);
                    var hit = parseKey(doc.get(F_ID));
                    if (hit != null) hits.add(hit);
                }
                return new Page(Collections.unmodifiableList(hits), top.totalHits.value(),
                        top.totalHits.relation() != TotalHits.Relation.EQUAL_TO);
            } finally {
                searcherManager.release(searcher);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Search failed", e);
        }
    }

    private static @Nullable Hit parseKey(@Nullable String key) {
        if (key == null) return null;
        try {
            return key.startsWith(CONVERSATION_KEY_PREFIX)
                    ? new Hit(Scope.CONVERSATION, Long.parseLong(key.substring(CONVERSATION_KEY_PREFIX.length())))
                    : new Hit(Scope.CHANNEL, Long.parseLong(key));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Map<Long, List<String>> groupFilenames(List<MessageFilenameRow> rows) {
        if (rows == null || rows.isEmpty()) return Map.of();
        var byMessage = new HashMap<Long, List<String>>();
        for (var row : rows) {
            byMessage.computeIfAbsent(row.messageId(), k -> new ArrayList<>()).add(row.filename());
        }
        return byMessage;
    }

    public record IndexedMessage(Long id, long tenantId, Long channelId, String author, String body,
                                 List<String> filenames) {
        public static List<IndexedMessage> fromRows(List<MessageIndexRow> rows,
                                                    Map<Long, List<String>> filenamesByMessage) {
            var docs = new ArrayList<IndexedMessage>(rows.size());
            for (var r : rows) {
                docs.add(new IndexedMessage(r.id(), r.tenantId(), r.containerId(), r.author(), r.bodyMarkdown(),
                        filenamesByMessage.getOrDefault(r.id(), List.of())));
            }
            return docs;
        }
    }

    public record IndexedConversationMessage(Long id, long tenantId, Long conversationId, String author,
                                             String body, List<String> filenames) {
        public static List<IndexedConversationMessage> fromRows(List<MessageIndexRow> rows,
                                                                Map<Long, List<String>> filenamesByMessage) {
            var docs = new ArrayList<IndexedConversationMessage>(rows.size());
            for (var r : rows) {
                docs.add(new IndexedConversationMessage(r.id(), r.tenantId(), r.containerId(), r.author(), r.bodyMarkdown(),
                        filenamesByMessage.getOrDefault(r.id(), List.of())));
            }
            return docs;
        }
    }
}
