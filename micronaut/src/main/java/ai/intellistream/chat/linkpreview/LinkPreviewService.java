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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Singleton
public class LinkPreviewService {

    private static final Logger log = LoggerFactory.getLogger(LinkPreviewService.class);
    private static final Pattern IMAGE_KEY = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Duration LAST_SEEN_BUMP_INTERVAL = Duration.ofHours(1);

    private final LinkPreviewProperties props;
    private final LinkPreviewRepository repository;
    private final LinkPreviewFetcher fetcher;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Path storageRoot;
    private final ExecutorService pool;
    private final ConcurrentHashMap<String, CompletableFuture<Optional<LinkPreviewDto>>> inFlight = new ConcurrentHashMap<>();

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
        this.pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(Math.max(1, props.getQueueCapacity())),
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

    public List<@Nullable LinkPreviewDto> previewsFor(List<String> bodies) {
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
        return previewsForHashes(urlHashes, distinct);
    }

    public List<@Nullable LinkPreviewDto> previewsForUrls(List<@Nullable String> urls) {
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
        return previewsForHashes(urlHashes, distinct);
    }

    private List<@Nullable LinkPreviewDto> previewsForHashes(List<String> urlHashes, Collection<String> distinct) {
        Map<String, LinkPreviewDto> byHash = new HashMap<>();
        for (var row : repository.findByUrlHashIn(distinct)) {
            if (row.isShowable()) byHash.put(row.urlHash(), LinkPreviewDto.from(row));
        }
        var out = new ArrayList<LinkPreviewDto>(urlHashes.size());
        for (var h : urlHashes) {
            out.add(h == null ? null : byHash.get(h));
        }
        return out;
    }

    public @Nullable LinkPreviewDto previewFor(@Nullable String body) {
        return previewsFor(List.of(body == null ? "" : body)).getFirst();
    }

    @ReadOnly
    public Optional<StoredImage> image(@Nullable String key) {
        if (key == null || !IMAGE_KEY.matcher(key).matches()) return Optional.empty();
        return repository.findByImageKey(key)
                .filter(LinkPreview::isShowable)
                .map(p -> new StoredImage(storageRoot.resolve(p.imageKey()).normalize(), p.imageContentType()))
                .filter(s -> s.path().startsWith(storageRoot) && Files.isRegularFile(s.path()));
    }

    public record StoredImage(Path path, String contentType) {}

    public void request(@Nullable String bodyMarkdown, Consumer<LinkPreviewDto> onReady) {
        if (!props.isEnabled()) return;
        var url = LinkUrls.firstPreviewable(bodyMarkdown).orElse(null);
        if (url == null) return;
        resolve(url).thenAccept(preview -> preview.ifPresent(dto -> {
            try {
                onReady.accept(dto);
            } catch (RuntimeException e) {
                log.warn("Link preview callback failed for {}: {}", hostOf(url), e.toString());
            }
        }));
    }

    public CompletableFuture<Optional<LinkPreviewDto>> resolve(String url) {
        var hash = LinkUrls.hash(url);
        var inFlightFuture = inFlight.computeIfAbsent(hash, h -> {
            var future = new CompletableFuture<Optional<LinkPreviewDto>>();
            try {
                pool.execute(() -> {
                    try {
                        future.complete(refresh(url, hash));
                    } catch (Throwable t) {
                        log.warn("Link preview for {} failed unexpectedly: {}", hostOf(url), t.toString());
                        future.complete(Optional.empty());
                    } finally {
                        inFlight.remove(h, future);
                    }
                });
            } catch (RuntimeException rejected) {
                log.warn("Link preview queue full ({} waiting); dropping a fetch", props.getQueueCapacity());
                // Return null so ConcurrentHashMap drops the reservation without inserting or
                // triggering a recursive remove() inside computeIfAbsent.
                return null;
            }
            return future;
        });
        return inFlightFuture != null ? inFlightFuture : CompletableFuture.completedFuture(Optional.empty());
    }

    private Optional<LinkPreviewDto> refresh(String url, String hash) {
        var cachedHit = txManager.executeWrite(status -> {
            var existing = repository.findByUrlHash(hash).orElse(null);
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

        Outcome outcome = fetch(url);
        LinkPreview saved;
        boolean committed = false;
        try {
            saved = txManager.executeWrite(status -> {
                var existing = repository.findByUrlHash(hash).orElse(null);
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
                repository.upsert(hash, url, st, title, desc, site,
                        outcome.imageKey, outcome.imageContentType, now, now);
                var persisted = repository.findByUrlHash(hash).orElse(null);
                if (previousImage != null && (persisted == null || !previousImage.equals(persisted.imageKey()))) {
                    ai.intellistream.chat.service.TxCallbacks.afterCommit(status,
                            () -> deleteImageQuietly(previousImage));
                }
                return persisted;
            });
            committed = true;
        } finally {
            if (!committed && outcome.imageKey != null) {
                deleteImageQuietly(outcome.imageKey);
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

    private Outcome fetch(String url) {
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
        if (page.imageUrl() != null) {
            var image = fetcher.fetchImage(page.imageUrl());
            if (image.isPresent()) {
                try {
                    var key = UUID.randomUUID().toString();
                    Files.write(storageRoot.resolve(key), image.get().bytes());
                    imageKey = key;
                    imageType = image.get().contentType();
                } catch (IOException e) {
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
                var keys = rows.stream().map(LinkPreview::imageKey).filter(k -> k != null).toList();
                repository.deleteByIdIn(ids);
                return new PurgeBatch(rows.size(), keys);
            });
            if (batch == null || batch.count() == 0) break;
            batch.imageKeys().forEach(this::deleteImageQuietly);
            totalPurged += batch.count();
            if (batch.count() < batchSize) break;
        }
        if (totalPurged > 0) {
            log.info("Link previews: purged {} unseen since {}", totalPurged, cutoff);
        }
    }

    private record PurgeBatch(int count, List<String> imageKeys) {}

    @ReadOnly
    public Collection<String> liveImageKeys() {
        return repository.findAllImageKeys();
    }

    private void deleteImageQuietly(String key) {
        if (key == null || key.isBlank()) return;
        var p = storageRoot.resolve(key).normalize();
        if (!p.startsWith(storageRoot) || p.equals(storageRoot)) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.debug("Link preview image {} not deleted: {}", key, e.toString());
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
