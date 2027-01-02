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

package ai.intellistream.chat.linkpreview;

import ai.intellistream.chat.domain.LinkPreview;
import ai.intellistream.chat.repository.LinkPreviewRepository;
import ai.intellistream.chat.web.dto.LinkPreviewDto;
import io.micronaut.scheduling.annotation.Scheduled;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Per-tenant link-preview cache and bounded SSRF-guarded fetcher. Preview images are stored under
 * {@code {storageRoot}/{tenantId}/{imageKey}} with a legacy flat fallback for migrated V21 rows.
 */
@Singleton
public class LinkPreviewService {

    private static final Logger log = LoggerFactory.getLogger(LinkPreviewService.class);
    private static final Pattern IMAGE_KEY = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Duration LAST_SEEN_BUMP_INTERVAL = Duration.ofHours(1);

    private record FetchKey(long tenantId, String urlHash) {}

    private final LinkPreviewProperties props;
    private final LinkPreviewRepository repository;
    private final LinkPreviewFetcher fetcher;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Path storageRoot;
    private final ExecutorService pool;
    private final int maxPerTenantInFlight;
    private final ConcurrentHashMap<Long, AtomicInteger> perTenantInFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<FetchKey, CompletableFuture<Optional<LinkPreviewDto>>> inFlight =
            new ConcurrentHashMap<>();

    @Inject
    public LinkPreviewService(LinkPreviewProperties props,
                              LinkPreviewRepository repository,
                              SynchronousTransactionManager<Connection> txManager) {
        this(props, repository, txManager, new LinkPreviewFetcher(new OutboundUrlGuard(), props));
    }

    public LinkPreviewService(LinkPreviewProperties props,
                              LinkPreviewRepository repository,
                              SynchronousTransactionManager<Connection> txManager,
                              LinkPreviewFetcher fetcher) {
        this.props = props;
        this.repository = repository;
        this.txManager = txManager;
        this.fetcher = fetcher;
        this.storageRoot = Path.of(props.getDir()).toAbsolutePath().normalize();
        var threads = Math.max(1, props.getThreads());
        int capacity = Math.max(1, props.getQueueCapacity());
        // Cap queued + active fetches per tenant so a single workspace posting slow-drip links
        // cannot fill the bounded work queue and starve unrelated tenants.
        this.maxPerTenantInFlight = Math.max(2, Math.min(32, capacity / 4));
        this.pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(capacity),
                r -> {
                    var t = new Thread(r, "link-preview");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @PostConstruct
    public void ensureStorage() throws IOException {
        Files.createDirectories(storageRoot);
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
        fetcher.close();
    }

    public boolean isEnabled() {
        return props.isEnabled();
    }

    public Path storageRoot() {
        return storageRoot;
    }

    public List<@Nullable LinkPreviewDto> previewsFor(long tenantId, List<String> bodies) {
        if (!props.isEnabled() || bodies.isEmpty()) {
            return Collections.nCopies(bodies.size(), null);
        }
        var urlHashes = new ArrayList<String>(bodies.size());
        var distinct = new LinkedHashSet<String>();
        for (var b : bodies) {
            var url = LinkUrls.firstPreviewable(b).orElse(null);
            if (url == null) {
                urlHashes.add(null);
            } else {
                var h = LinkUrls.hash(url);
                urlHashes.add(h);
                distinct.add(h);
            }
        }
        if (distinct.isEmpty()) {
            return Collections.nCopies(bodies.size(), null);
        }
        return previewsForHashes(tenantId, urlHashes, distinct);
    }

    public List<@Nullable LinkPreviewDto> previewsForUrls(long tenantId, List<@Nullable String> urls) {
        if (!props.isEnabled() || urls.isEmpty()) {
            return Collections.nCopies(urls.size(), null);
        }
        var urlHashes = new ArrayList<String>(urls.size());
        var distinct = new LinkedHashSet<String>();
        for (var url : urls) {
            if (url == null) {
                urlHashes.add(null);
            } else {
                var h = LinkUrls.hash(url);
                urlHashes.add(h);
                distinct.add(h);
            }
        }
        if (distinct.isEmpty()) {
            return Collections.nCopies(urls.size(), null);
        }
        return previewsForHashes(tenantId, urlHashes, distinct);
    }

    private List<@Nullable LinkPreviewDto> previewsForHashes(long tenantId, List<String> urlHashes,
                                                             Collection<String> distinct) {
        Map<String, LinkPreviewDto> byHash = new HashMap<>();
        for (var row : repository.findByTenantIdAndUrlHashIn(tenantId, distinct)) {
            if (row.isShowable()) byHash.put(row.urlHash(), LinkPreviewDto.from(row));
        }
        var out = new ArrayList<LinkPreviewDto>(urlHashes.size());
        for (var h : urlHashes) {
            out.add(h == null ? null : byHash.get(h));
        }
        return out;
    }

    public @Nullable LinkPreviewDto previewFor(long tenantId, @Nullable String body) {
        return previewsFor(tenantId, List.of(body == null ? "" : body)).getFirst();
    }

    @ReadOnly
    public Optional<StoredImage> image(long tenantId, @Nullable String key) {
        if (key == null || !IMAGE_KEY.matcher(key).matches()) return Optional.empty();
        return repository.findByTenantIdAndImageKey(tenantId, key)
                .filter(LinkPreview::isShowable)
                .map(p -> {
                    Path path = resolveImagePath(p.tenantId(), p.imageKey());
                    return path == null ? null : new StoredImage(path, p.imageContentType());
                })
                .filter(s -> s != null && Files.isRegularFile(s.path()));
    }

    public record StoredImage(Path path, String contentType) {}

    public void request(long tenantId, @Nullable String bodyMarkdown, Consumer<LinkPreviewDto> onReady) {
        if (!props.isEnabled()) return;
        var url = LinkUrls.firstPreviewable(bodyMarkdown).orElse(null);
        if (url == null) return;
        resolve(tenantId, url).thenAccept(preview -> preview.ifPresent(dto -> {
            try {
                onReady.accept(dto);
            } catch (RuntimeException e) {
                log.warn("Link preview callback failed for {}: {}", hostOf(url), e.toString());
            }
        }));
    }

    public CompletableFuture<Optional<LinkPreviewDto>> resolve(long tenantId, String url) {
        var hash = LinkUrls.hash(url);
        var fetchKey = new FetchKey(tenantId, hash);
        var inFlightFuture = inFlight.computeIfAbsent(fetchKey, k -> {
            if (!tryAcquireTenantSlot(tenantId)) {
                log.debug("Per-tenant link preview cap ({}) reached for tenant {}; dropping fetch",
                        maxPerTenantInFlight, tenantId);
                return null;
            }
            var future = new CompletableFuture<Optional<LinkPreviewDto>>();
            try {
                pool.execute(() -> {
                    try {
                        future.complete(refresh(tenantId, url, hash));
                    } catch (Throwable t) {
                        log.warn("Link preview for {} failed unexpectedly: {}", hostOf(url), t.toString());
                        future.complete(Optional.empty());
                    } finally {
                        releaseTenantSlot(tenantId);
                        inFlight.remove(k, future);
                    }
                });
            } catch (RuntimeException rejected) {
                releaseTenantSlot(tenantId);
                log.warn("Link preview queue full ({} waiting); dropping a fetch", props.getQueueCapacity());
                return null;
            }
            return future;
        });
        return inFlightFuture != null ? inFlightFuture : CompletableFuture.completedFuture(Optional.empty());
    }

    private boolean tryAcquireTenantSlot(long tenantId) {
        boolean[] acquired = {false};
        perTenantInFlight.compute(tenantId, (tid, counter) -> {
            if (counter == null) {
                acquired[0] = true;
                return new AtomicInteger(1);
            }
            if (counter.get() < maxPerTenantInFlight) {
                counter.incrementAndGet();
                acquired[0] = true;
            }
            return counter;
        });
        return acquired[0];
    }

    private void releaseTenantSlot(long tenantId) {
        perTenantInFlight.computeIfPresent(tenantId, (tid, counter) ->
                counter.decrementAndGet() <= 0 ? null : counter);
    }

    private Optional<LinkPreviewDto> refresh(long tenantId, String url, String hash) {
        var cachedHit = txManager.executeWrite(status -> {
            var existing = repository.findByTenantIdAndUrlHash(tenantId, hash).orElse(null);
            if (existing == null || !isFresh(existing)) {
                return null;
            }
            Instant now = Instant.now();
            if (existing.lastSeenAt() == null
                    || Duration.between(existing.lastSeenAt(), now).compareTo(LAST_SEEN_BUMP_INTERVAL) >= 0) {
                repository.touchLastSeen(existing.id(), now);
            }
            return existing.isShowable() ? Optional.of(LinkPreviewDto.from(existing)) : Optional.<LinkPreviewDto>empty();
        });
        if (cachedHit != null) {
            return cachedHit;
        }

        Outcome outcome = fetch(tenantId, url);
        LinkPreview saved;
        boolean committed = false;
        try {
            saved = txManager.executeWrite(status -> {
                var existing = repository.findByTenantIdAndUrlHash(tenantId, hash).orElse(null);
                String previousImage = existing == null ? null : existing.imageKey();
                Instant now = Instant.now();
                LinkPreview.Status st = switch (outcome.kind) {
                    case FETCHED -> LinkPreview.Status.FETCHED;
                    case EMPTY -> LinkPreview.Status.EMPTY;
                    case FAILED -> LinkPreview.Status.FAILED;
                };
                String title = outcome.meta == null ? null : outcome.meta.title();
                String desc = outcome.meta == null ? null : outcome.meta.description();
                String site = outcome.meta == null ? null : outcome.meta.siteName();
                repository.upsert(tenantId, hash, url, st, title, desc, site,
                        outcome.imageKey, outcome.imageContentType, now, now);
                var persisted = repository.findByTenantIdAndUrlHash(tenantId, hash).orElse(null);
                if (previousImage != null && (persisted == null || !previousImage.equals(persisted.imageKey()))) {
                    ai.intellistream.chat.service.TxCallbacks.afterCommit(status,
                            () -> deleteImageQuietly(tenantId, previousImage));
                }
                return persisted;
            });
            committed = true;
        } finally {
            if (!committed && outcome.imageKey != null) {
                deleteImageQuietly(tenantId, outcome.imageKey);
            }
        }
        if (saved == null) return Optional.empty();
        return saved.isShowable() ? Optional.of(LinkPreviewDto.from(saved)) : Optional.empty();
    }

    private boolean isFresh(LinkPreview row) {
        var age = Duration.between(row.fetchedAt(), Instant.now());
        return row.isShowable()
                ? age.compareTo(props.getRefreshAfter()) < 0
                : age.compareTo(props.getRetryFailedAfter()) < 0;
    }

    private enum Kind { FETCHED, EMPTY, FAILED }

    private record Outcome(Kind kind, LinkPreviewFetcher.@Nullable PageMeta meta,
                           @Nullable String imageKey, @Nullable String imageContentType) {
        static Outcome failed() { return new Outcome(Kind.FAILED, null, null, null); }
        static Outcome empty() { return new Outcome(Kind.EMPTY, null, null, null); }
    }

    private Outcome fetch(long tenantId, String url) {
        // Bound the combined HTML + optional image fetch under one overall deadline from the start
        // of the preview fetch so slow redirect chains cannot multiply timeout budgets.
        // Note: calls fetchPage(url) (which enforces the same single-fetch timeout across redirect
        // hops) to keep compatibility with unit-test mocks; image fetch uses the remaining budget.
        long deadlineNanos = System.nanoTime() + props.getTimeout().toNanos();
        Optional<LinkPreviewFetcher.PageMeta> meta;
        try {
            meta = fetcher.fetchPage(url);
        } catch (OutboundUrlGuard.RefusedException e) {
            log.info("Link preview refused for {}: {}", hostOf(url), e.getMessage());
            return Outcome.failed();
        } catch (IOException e) {
            log.debug("Link preview for {} not fetched: {}", hostOf(url), e.getMessage());
            return Outcome.failed();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.failed();
        }
        if (meta.isEmpty()) {
            return Outcome.empty();
        }
        var page = meta.get();
        String imageKey = null;
        String imageType = null;
        if (page.imageUrl() != null && (deadlineNanos - System.nanoTime()) > 0) {
            var image = fetcher.fetchImage(page.imageUrl(), deadlineNanos);
            if (image.isPresent()) {
                var key = UUID.randomUUID().toString();
                Path target = storageRoot.resolve(Long.toString(tenantId)).resolve(key).normalize();
                if (!target.startsWith(storageRoot)) {
                    throw new IllegalStateException("Link preview image path escaped storage root");
                }
                try {
                    Files.createDirectories(target.getParent());
                    Files.write(target, image.get().bytes());
                    imageKey = key;
                    imageType = image.get().contentType();
                } catch (IOException e) {
                    try { Files.deleteIfExists(target); } catch (IOException ignored) {}
                    log.warn("Link preview image for {} not stored: {}", hostOf(url), e.toString());
                }
            }
        }
        return new Outcome(Kind.FETCHED, page, imageKey, imageType);
    }

    @Scheduled(fixedDelay = "${ichat.link-previews.purge-interval-ms:86400000}ms",
               initialDelay = "${ichat.link-previews.purge-initial-delay-ms:600000}ms")
    public void purgeStale() {
        if (!props.isEnabled()) return;
        var cutoff = Instant.now().minus(props.getRetention());
        final int batchSize = 500;
        int totalPurged = 0;
        while (true) {
            var batch = txManager.executeWrite(status -> {
                var rows = repository.findStaleBefore(cutoff, batchSize);
                if (rows.isEmpty()) return null;
                var ids = rows.stream().map(LinkPreview::id).toList();
                var targets = rows.stream()
                        .filter(r -> r.imageKey() != null)
                        .map(r -> new ImageTarget(r.tenantId(), r.imageKey()))
                        .toList();
                repository.deleteByIdIn(ids);
                return new PurgeBatch(rows.size(), targets);
            });
            if (batch == null || batch.count() == 0) break;
            batch.imageTargets().forEach(t -> deleteImageQuietly(t.tenantId(), t.imageKey()));
            totalPurged += batch.count();
            if (batch.count() < batchSize) break;
        }
        if (totalPurged > 0) {
            log.info("Link previews: purged {} unseen since {}", totalPurged, cutoff);
        }
    }

    private record ImageTarget(long tenantId, String imageKey) {}
    private record PurgeBatch(int count, List<ImageTarget> imageTargets) {}

    /**
     * Returns all live on-disk relative paths under {@code storageRoot} (both new
     * {@code "{tenantId}/{imageKey}"} paths and legacy flat {@code "{imageKey}"} paths).
     */
    @ReadOnly
    public Collection<String> liveImageKeys() {
        var rows = repository.findAllTenantImageKeys();
        Set<String> keys = new LinkedHashSet<>(rows.size() * 2);
        for (var row : rows) {
            if (row.imageKey() != null && !row.imageKey().isBlank()) {
                keys.add(row.tenantId() + "/" + row.imageKey());
                keys.add(row.imageKey());
            }
        }
        return keys;
    }

    private @Nullable Path resolveImagePath(long tenantId, @Nullable String key) {
        if (key == null || key.isBlank()) return null;
        Path tenantPath = storageRoot.resolve(Long.toString(tenantId)).resolve(key).normalize();
        if (tenantPath.startsWith(storageRoot) && Files.isRegularFile(tenantPath)) {
            return tenantPath;
        }
        Path legacyPath = storageRoot.resolve(key).normalize();
        if (legacyPath.startsWith(storageRoot) && !legacyPath.equals(storageRoot) && Files.isRegularFile(legacyPath)) {
            return legacyPath;
        }
        return null;
    }

    private void deleteImageQuietly(long tenantId, String key) {
        if (key == null || key.isBlank()) return;
        Path tenantPath = storageRoot.resolve(Long.toString(tenantId)).resolve(key).normalize();
        if (tenantPath.startsWith(storageRoot) && !tenantPath.equals(storageRoot)) {
            try {
                Files.deleteIfExists(tenantPath);
            } catch (IOException e) {
                log.debug("Link preview image {} not deleted: {}", tenantPath, e.toString());
            }
        }
        Path legacyPath = storageRoot.resolve(key).normalize();
        if (legacyPath.startsWith(storageRoot) && !legacyPath.equals(storageRoot)) {
            try {
                Files.deleteIfExists(legacyPath);
            } catch (IOException e) {
                log.debug("Legacy link preview image {} not deleted: {}", legacyPath, e.toString());
            }
        }
    }

    private static String hostOf(String url) {
        try {
            var host = URI.create(url).getHost();
            return host == null ? "?" : host;
        } catch (IllegalArgumentException e) {
            return "?";
        }
    }
}
