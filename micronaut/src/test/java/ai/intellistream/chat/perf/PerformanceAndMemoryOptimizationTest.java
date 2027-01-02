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

package ai.intellistream.chat.perf;

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.service.ChannelAccessCache;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MentionService;
import ai.intellistream.chat.ws.WsClient;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.json.JsonMapper;
import io.micronaut.websocket.WebSocketSession;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies correctness, memory bounds, and safety of the performance optimizations across
 * {@link WsHub}, {@link ChannelAccessCache}, {@link RateLimiter}, {@link MarkdownRenderer},
 * {@link MentionService}, and frontend JS flush ordering.
 */
class PerformanceAndMemoryOptimizationTest {

    @Test
    void wsHubSendRawJsonToUserIdsSharesSingleDirectByteBufAndReleasesCleanly() {
        var hub = new WsHub(JsonMapper.createDefault());
        Channel ch1 = mockWritableNettyChannel();
        Channel ch2 = mockWritableNettyChannel();

        var c1 = new WsClient(mockSession("s1"), ch1, user(1L, "alice"), Instant.now());
        var c2 = new WsClient(mockSession("s2"), ch2, user(2L, "bob"), Instant.now());
        hub.register(c1);
        hub.register(c2);
        hub.subscribe(c1, "sub-1", WsHub.userQueueInternalKey(1L, "/user/queue/channel-alerts"));
        hub.subscribe(c2, "sub-2", WsHub.userQueueInternalKey(2L, "/user/queue/channel-alerts"));

        int delivered = hub.sendRawJsonToUserIds(
                List.of(1L, 2L, 999L),
                "/user/queue/channel-alerts",
                "{\"type\":\"created\",\"id\":\"42\"}");
        assertThat(delivered).isEqualTo(2);

        ArgumentCaptor<Object> cap1 = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> cap2 = ArgumentCaptor.forClass(Object.class);
        verify(ch1, times(1)).writeAndFlush(cap1.capture(), any());
        verify(ch2, times(1)).writeAndFlush(cap2.capture(), any());

        TextWebSocketFrame f1 = (TextWebSocketFrame) cap1.getValue();
        TextWebSocketFrame f2 = (TextWebSocketFrame) cap2.getValue();
        try {
            assertThat(f1.content().isDirect()).isTrue();
            assertThat(f2.content().isDirect()).isTrue();
            assertThat(f1.content().toString(StandardCharsets.UTF_8))
                    .isEqualTo("{\"op\":\"event\",\"dest\":\"/user/queue/channel-alerts\",\"body\":{\"type\":\"created\",\"id\":\"42\"}}");
            assertThat(f2.content().toString(StandardCharsets.UTF_8))
                    .isEqualTo(f1.content().toString(StandardCharsets.UTF_8));
        } finally {
            f1.release();
            f2.release();
        }
        assertThat(f1.refCnt()).isZero();
        assertThat(f2.refCnt()).isZero();
    }

    @Test
    void channelAccessCacheTwoLevelEvictionIsAccurateAndStrictlyBounded() {
        var cache = new ChannelAccessCache(60, 1024);
        cache.rememberWriteAccess(10L, 1L);
        cache.rememberWriteAccess(10L, 2L);
        cache.rememberWriteAccess(20L, 1L);
        assertThat(cache.writeAccessSize()).isEqualTo(3);

        assertThat(cache.hasWriteAccess(10L, 1L)).isTrue();
        assertThat(cache.hasWriteAccess(10L, 2L)).isTrue();
        assertThat(cache.hasWriteAccess(20L, 1L)).isTrue();

        cache.evictMember(10L, 1L);
        assertThat(cache.hasWriteAccess(10L, 1L)).isFalse();
        assertThat(cache.hasWriteAccess(10L, 2L)).isTrue();
        assertThat(cache.writeAccessSize()).isEqualTo(2);

        cache.evictChannel(10L);
        assertThat(cache.hasWriteAccess(10L, 2L)).isFalse();
        assertThat(cache.hasWriteAccess(20L, 1L)).isTrue();
        assertThat(cache.writeAccessSize()).isEqualTo(1);

        // Filling well past maxEntries (1024) must evict and stay strictly <= maxEntries
        for (long uid = 1; uid <= 1500; uid++) {
            cache.rememberWriteAccess(99L + (uid % 5), uid);
        }
        assertThat(cache.writeAccessSize()).isLessThanOrEqualTo(1024);
        assertThat(cache.hasWriteAccess(99L, 1500L)).isTrue();

        cache.clear();
        assertThat(cache.writeAccessSize()).isZero();
    }

    @Test
    void rateLimiterFastPathIsThreadSafeAndEnforcesBucketCeiling() throws Exception {
        var limiter = new RateLimiter(true, 1024);
        var allowed = new AtomicInteger();
        int threads = 8;
        int perThread = 25;
        var latch = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        latch.await();
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    for (int i = 0; i < perThread; i++) {
                        if (limiter.tryAcquire("alice", "ws-send", 30, Duration.ofMinutes(1))) {
                            allowed.incrementAndGet();
                        }
                    }
                });
            }
            latch.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(allowed.get()).isEqualTo(30);
        assertThat(limiter.isOverLimit("alice", "ws-send", 30, Duration.ofMinutes(1))).isTrue();

        // High-cardinality flood must stay strictly bounded <= maxBuckets while preserving newest buckets
        for (int i = 0; i < 2500; i++) {
            limiter.tryAcquire("ip-" + i, "probe", 10, Duration.ofMinutes(1));
            if (i == 2400) {
                // Touch an active user late in the flood so it is newer than older one-shot keys
                limiter.tryAcquire("hot-user", "ws-send", 1, Duration.ofMinutes(1));
            }
        }
        assertThat(limiter.bucketCount()).isLessThanOrEqualTo(1024);
        // Active recent user was not evicted by oldest-first eviction
        assertThat(limiter.isOverLimit("hot-user", "ws-send", 1, Duration.ofMinutes(1))).isTrue();
    }

    @Test
    void markdownRendererFastPathMatchesCommonMarkAndPreservesSanitization() {
        var mentions = mock(MentionService.class);
        var renderer = new MarkdownRenderer(mentions);

        // Apostrophes and standalone '!' render cleanly via fast path
        assertThat(renderer.render("It's working!", Set.of())).isEqualTo("<p>It's working!</p>");
        assertThat(renderer.render("Don't forget!", Set.of())).isEqualTo("<p>Don't forget!</p>");

        // Image syntax `![alt](url)` must NOT hit fast path and must be stripped by Safelist.basic()
        assertThat(renderer.render("![alt](https://example.com/x.png)", Set.of())).doesNotContain("<img");

        // Uppercase CLASS= and newline in <a\nhref=...> must still be sanitized & hardened
        String uppercaseClass = renderer.render("<code CLASS=\"evil\">hello</code>", Set.of());
        assertThat(uppercaseClass).contains("<code>hello</code>").doesNotContain("evil");

        String newlineAnchor = renderer.render("<a\nhref=\"https://example.com\">click</a>", Set.of());
        assertThat(newlineAnchor)
                .contains("rel=\"noopener noreferrer nofollow\"")
                .contains("target=\"_blank\"");
    }

    @Test
    void frontendLiveAppendQueueFlushesOnVisibilityAndBeforeMutations() throws Exception {
        String chatJs = Files.readString(Path.of("../src/main/resources/static/js/chat/index.js"));
        String convJs = Files.readString(Path.of("../src/main/resources/static/js/conversation.js"));

        // Both pages flush liveAppendQueue on any visibility change (hidden OR visible)
        assertThat(chatJs).contains("if (liveAppendQueue.length) flushLiveAppends();")
                .doesNotContain("if (!document.hidden && liveAppendQueue.length)");
        assertThat(convJs).contains("if (liveAppendQueue.length) flushLiveAppends();")
                .doesNotContain("if (!document.hidden && liveAppendQueue.length)");

        // Flush ordering before every mutation / HTTP fallback path in both feeds
        assertThat(chatJs)
                .contains("event.type === 'updated') {\n        flushLiveAppends();\n        replaceMessageDom")
                .contains("event.type === 'deleted') {\n        flushLiveAppends();\n        removeMessageDom")
                .contains("event.type === 'link-preview') {\n        flushLiveAppends();")
                .contains("event.type === 'poll-vote') {\n        flushLiveAppends();\n        applyPollUpdate")
                .contains("if (dto) {\n          flushLiveAppends();\n          appendMessage(dto);");
        assertThat(convJs)
                .contains("payload.type === 'message-updated') {\n      flushLiveAppends();")
                .contains("payload.type === 'link-preview') {\n      flushLiveAppends();")
                .contains("payload.type === 'message-deleted') {\n      flushLiveAppends();")
                .contains("if (dto) {\n        flushLiveAppends();\n        appendMessage(dto);");

        // Both WS client files share identical extractEventFrame logic matching WsHub.buildEventWireFrame
        String workerJs = Files.readString(Path.of("src/main/resources/static/js/ws-shared-worker.js"));
        String sharedJs = Files.readString(Path.of("src/main/resources/static/js/shared-stomp.js"));
        String workerFn = extractFunctionNormalized(workerJs, "function extractEventFrame(raw)");
        String sharedFn = extractFunctionNormalized(sharedJs, "function extractEventFrame(raw)");
        assertThat(workerFn).isNotEmpty().isEqualTo(sharedFn);
    }

    private static String extractFunctionNormalized(String source, String signature) {
        int start = source.indexOf(signature);
        assertThat(start).as("missing %s", signature).isGreaterThanOrEqualTo(0);
        int brace = source.indexOf('{', start);
        int depth = 0;
        int end = -1;
        for (int i = brace; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) {
                end = i + 1;
                break;
            }
        }
        assertThat(end).isGreaterThan(brace);
        return source.substring(start, end)
                .replaceAll("//[^\\n]*", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static Channel mockWritableNettyChannel() {
        Channel ch = mock(Channel.class);
        EventLoop loop = mock(EventLoop.class);
        when(ch.isActive()).thenReturn(true);
        when(ch.isOpen()).thenReturn(true);
        when(ch.isWritable()).thenReturn(true);
        when(ch.alloc()).thenReturn(ByteBufAllocator.DEFAULT);
        when(ch.eventLoop()).thenReturn(loop);
        return ch;
    }

    private static WebSocketSession mockSession(String id) {
        WebSocketSession s = mock(WebSocketSession.class);
        when(s.getId()).thenReturn(id);
        when(s.isOpen()).thenReturn(true);
        return s;
    }

    private static User user(long id, String username) {
        return new User(id, Tenant.DEFAULT_TENANT_ID, "sub-" + id, username, username + "@example.test", true,
                username, Instant.now(), "default", false, null, null, null,
                null, null, false, null, null, false, null, null,
                null, null, null, null, false, null, null, null);
    }
}
