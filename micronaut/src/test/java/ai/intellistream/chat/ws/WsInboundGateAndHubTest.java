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

package ai.intellistream.chat.ws;

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.moderation.SuspensionRegistry;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.UnauthenticatedException;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.simple.SimpleHttpRequest;
import io.micronaut.json.JsonMapper;
import io.micronaut.websocket.CloseReason;
import io.micronaut.websocket.WebSocketSession;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WsInboundGateAndHubTest {

    private static User userWithId(long id, String username) {
        var base = User.createNew(Tenant.DEFAULT_TENANT_ID, "sub-" + id, username, username + "@example.test", true, username, false);
        return new User(id, Tenant.DEFAULT_TENANT_ID, base.subject(), base.username(), base.email(), base.emailVerified(),
                base.displayName(), base.createdAt(), base.theme(), base.tutorialDismissed(),
                base.zoneId(), base.oidcZoneId(), base.detectedZoneId(), base.hourCycle(), base.dateStyle(),
                base.zonePromptDismissed(), base.notifyDefault(), base.notifyDmDefault(),
                base.emailNotifyEnabled(), base.emailNotifyDelayMinutes(), base.emailNotifyRepeatMinutes(),
                base.avatarStorageKey(), base.avatarContentType(), base.avatarUpdatedAt(),
                base.lastActiveAt(), base.admin(), base.suspendedAt(), base.suspendedBy(), base.suspensionNote());
    }

    private static WsClient mockClient(String sessionId, User user, List<String> sentSink) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(sessionId);
        when(session.isOpen()).thenReturn(true);
        when(session.sendAsync(anyString())).thenAnswer(inv -> {
            sentSink.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(inv.getArgument(0));
        });
        return new WsClient(session, null, user, Instant.now());
    }

    @Test
    void denyByDefaultWildcardsNonAppSendsAndUserQueueIsolation() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        var suspensions = new SuspensionRegistry(null, null);
        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(true), suspensions, List.of());

        List<String> aliceSent = new ArrayList<>();
        List<String> bobSent = new ArrayList<>();
        var alice = mockClient("s-alice", userWithId(1L, "alice"), aliceSent);
        var bob = mockClient("s-bob", userWithId(2L, "bob"), bobSent);
        hub.register(alice);
        hub.register(bob);

        // Wildcards and non-allowlisted destinations are denied
        for (String bad : List.of("/topic/channels/*", "/topic/**", "/queue/notices",
                "/user/alice/queue/notices", "/topic/channels/1/extra/nested", "/app/channels/1/send")) {
            assertThatThrownBy(() -> gate.handleSubscribe(alice, new WsFrame("sub", "1", bad, null, null, null)))
                    .isInstanceOf(AccessDeniedException.class);
        }

        // Non-/app/ sends are denied
        for (String badSend : List.of("/topic/channels/1", "/user/bob/queue/notices", "/queue/x", "")) {
            assertThatThrownBy(() -> gate.resolveSendHandler(alice, new WsFrame("send", null, badSend, null, null, null)))
                    .isInstanceOf(AccessDeniedException.class);
        }

        // Open destinations work, and /user/queue/* is strictly isolated per userId
        gate.handleSubscribe(alice, new WsFrame("sub", "q1", "/user/queue/channel-alerts", true, null, null));
        gate.handleSubscribe(bob, new WsFrame("sub", "q2", "/user/queue/channel-alerts", false, null, null));
        assertThat(aliceSent).containsExactly("{\"op\":\"ack\",\"id\":\"q1\"}");
        aliceSent.clear();

        hub.sendToUser(1L, "/user/queue/channel-alerts", Map.of("channelId", 99));
        assertThat(aliceSent).hasSize(1);
        assertThat(aliceSent.getFirst()).contains("\"dest\":\"/user/queue/channel-alerts\"").contains("\"channelId\":99");
        assertThat(bobSent).isEmpty();
    }

    @Test
    void enforcesMax512SubscriptionsPerSessionFreesOnUnsubAndRevocation() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        doNothing().when(authorizer).requireChannelRead(anyLong(), any());
        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false), new SuspensionRegistry(null, null), List.of());

        List<String> sink = new ArrayList<>();
        var alice = mockClient("s-cap", userWithId(10L, "alice"), sink);
        hub.register(alice);

        for (int i = 1; i <= WsClient.MAX_ACTIVE_SUBSCRIPTIONS; i++) {
            gate.handleSubscribe(alice, new WsFrame("sub", "sub-" + i, "/topic/channels/" + i, null, null, null));
        }
        assertThat(alice.activeSubscriptionCount()).isEqualTo(WsClient.MAX_ACTIVE_SUBSCRIPTIONS);

        // 513th distinct subscription is rejected
        assertThatThrownBy(() -> gate.handleSubscribe(
                alice, new WsFrame("sub", "sub-513", "/topic/channels/513", null, null, null)))
                .isInstanceOf(AccessDeniedException.class);

        // Unsubscribing 1 frees a slot
        gate.handleUnsubscribe(alice, new WsFrame("unsub", "sub-1", null, null, null, null));
        assertThat(alice.activeSubscriptionCount()).isEqualTo(WsClient.MAX_ACTIVE_SUBSCRIPTIONS - 1);
        gate.handleSubscribe(alice, new WsFrame("sub", "sub-513", "/topic/channels/513", null, null, null));
        assertThat(alice.activeSubscriptionCount()).isEqualTo(WsClient.MAX_ACTIVE_SUBSCRIPTIONS);

        // Server-side channel revocation removes both topic + subtopic and frees slots
        int revoked = hub.revokeChannelSubscription(513L, 10L);
        assertThat(revoked).isEqualTo(1);
        assertThat(alice.activeSubscriptionCount()).isEqualTo(WsClient.MAX_ACTIVE_SUBSCRIPTIONS - 1);
        assertThat(hub.broadcast("/topic/channels/513", Map.of("msg", "secret"))).isZero();
    }

    @Test
    void crossSessionSubscribeCapAndSuspensionEviction() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        var suspensions = new SuspensionRegistry(null, null);
        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(true), suspensions, List.of());

        var user = userWithId(20L, "flooder");
        var c1 = mockClient("s1", user, new ArrayList<>());
        var c2 = mockClient("s2", user, new ArrayList<>());
        var c3 = mockClient("s3", user, new ArrayList<>());
        hub.register(c1);
        hub.register(c2);
        hub.register(c3);

        // 2000 on s1 + 2000 on s2 = 4000 (cross-session per-user ceiling)
        for (int i = 0; i < WsClient.SUBSCRIBE_LIMIT_PER_MIN; i++) {
            gate.handleSubscribe(c1, new WsFrame("sub", "same", "/topic/presence", null, null, null));
        }
        // 2001st on s1 hits per-session cap
        assertThatThrownBy(() -> gate.handleSubscribe(c1, new WsFrame("sub", "same", "/topic/presence", null, null, null)))
                .isInstanceOf(RateLimitExceededException.class);

        for (int i = 0; i < WsClient.SUBSCRIBE_LIMIT_PER_MIN; i++) {
            gate.handleSubscribe(c2, new WsFrame("sub", "same", "/topic/presence", null, null, null));
        }
        // Opening s3 cannot bypass the 4000/min cross-session per-user cap
        assertThatThrownBy(() -> gate.handleSubscribe(c3, new WsFrame("sub", "same", "/topic/presence", null, null, null)))
                .isInstanceOf(RateLimitExceededException.class);

        // Suspending the user rejects frames and closes all open sockets with 1008
        suspensions.suspend(user);
        assertThatThrownBy(() -> gate.handleSubscribe(c3, new WsFrame("sub", "x", "/topic/presence", null, null, null)))
                .isInstanceOf(AccountSuspendedException.class);
        verify(c1.session()).close(WsHub.SUSPENDED_CLOSE);
        verify(c2.session()).close(WsHub.SUSPENDED_CLOSE);
        verify(c3.session()).close(WsHub.SUSPENDED_CLOSE);
        assertThat(hub.liveSessionCount()).isZero();
    }

    @Test
    void originCheckBlocksCrossSiteUpgradesAndIgnoresUntrustedForwardedHost() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        InetAddress publicPeer = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 5});

        // Absent Origin (non-browser client) allowed
        assertThat(WsEndpoint.isOriginAllowed(upgradeReq(publicPeer, "chat.example.test", null, null, null))).isTrue();

        // Exact same-origin HTTP and HTTPS allowed
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(publicPeer, "chat.example.test:8080", "http://chat.example.test:8080", null, null))).isTrue();
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(loopback, "internal:8080", "https://chat.example.test", "chat.example.test", "https"))).isTrue();

        // Cross-origin host, wrong port, HTTPS downgrade, malformed Origin rejected
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(publicPeer, "chat.example.test", "https://evil.example.test", null, null))).isFalse();
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(publicPeer, "chat.example.test:8080", "http://chat.example.test:9090", null, null))).isFalse();
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(loopback, "chat.example.test", "http://chat.example.test", null, "https"))).isFalse();
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(publicPeer, "chat.example.test", "not a uri", null, null))).isFalse();

        // Public peer cannot spoof X-Forwarded-Host to make evil.example match
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(publicPeer, "chat.example.test", "https://evil.example.test", "evil.example.test", "https"))).isFalse();

        // nginx on non-default port ($host without :port + X-Forwarded-Port: 8443)
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(loopback, "chat.example.test", "https://chat.example.test:8443",
                        "chat.example.test", "https", "8443"))).isTrue();
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(loopback, "chat.example.test", "https://chat.example.test",
                        "chat.example.test", "https", "8443"))).isFalse();

        // ALB / SNI proxy (Host: chat.example.test:8080 + X-Forwarded-Proto: https + X-Forwarded-Port: 443)
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(loopback, "chat.example.test:8080", "https://chat.example.test",
                        null, "https", "443"))).isTrue();

        // Missing Host and X-Forwarded-Host fails closed when Origin is present
        assertThat(WsEndpoint.isOriginAllowed(
                upgradeReq(loopback, null, "https://chat.example.test", null, "https", "443"))).isFalse();
    }

    @Test
    void slowConsumerUnwritableChannelEvictedWith1013OnDurableTopicButSkippedOnTyping() {
        var hub = new WsHub(JsonMapper.createDefault());
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("s-slow");
        when(session.isOpen()).thenReturn(true);

        Channel nettyCh = mock(Channel.class);
        EventLoop eventLoop = mock(EventLoop.class);
        when(nettyCh.isActive()).thenReturn(true);
        when(nettyCh.isOpen()).thenReturn(true);
        when(nettyCh.isWritable()).thenReturn(false);
        when(nettyCh.eventLoop()).thenReturn(eventLoop);

        var slow = new WsClient(session, nettyCh, userWithId(40L, "slowpoke"), Instant.now());
        hub.register(slow);
        hub.subscribe(slow, "t1", "/topic/channels/7/typing");
        hub.subscribe(slow, "c1", "/topic/channels/7");

        // Ephemeral /typing drop does NOT disconnect the socket
        assertThat(hub.broadcast("/topic/channels/7/typing", Map.of("user", "bob"))).isZero();
        assertThat(hub.droppedSlowConsumerFrames()).isEqualTo(1);
        assertThat(hub.slowConsumerEvictions()).isZero();
        assertThat(hub.liveSessionCount()).isEqualTo(1);
        verify(session, never()).close(any());

        // Durable channel message triggers 1013 eviction + unregister + forced Netty channel close timer
        assertThat(hub.broadcast("/topic/channels/7", Map.of("id", 101, "body", "hello"))).isZero();
        assertThat(hub.slowConsumerEvictions()).isEqualTo(1);
        assertThat(hub.liveSessionCount()).isZero();
        assertThat(hub.subscriberCount("/topic/channels/7")).isZero();
        verify(session).close(WsHub.SLOW_CONSUMER_CLOSE);
        verify(eventLoop).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    void subUnsubSerialOrderingPreventsGhostSubscriptions() throws Exception {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        CountDownLatch subEntered = new CountDownLatch(1);
        CountDownLatch releaseSub = new CountDownLatch(1);
        var user = userWithId(50L, "racer");
        doAnswer(inv -> {
            subEntered.countDown();
            releaseSub.await(5, TimeUnit.SECONDS);
            return null;
        }).when(authorizer).requireChannelRead(55L, user);

        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false), new SuspensionRegistry(null, null), List.of());
        var client = mockClient("s-order", user, new ArrayList<>());
        hub.register(client);

        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            CountDownLatch unsubFinished = new CountDownLatch(1);
            assertThat(client.enqueueSerial(exec, () ->
                    gate.handleSubscribe(client, new WsFrame("sub", "r55", "/topic/channels/55", null, null, null))))
                    .isTrue();
            assertThat(subEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // unsub arrives while sub is still blocked in authorization — must queue BEHIND sub
            assertThat(client.runInlineOrEnqueueSerial(exec, () -> {
                gate.handleUnsubscribe(client, new WsFrame("unsub", "r55", "/topic/channels/55", null, null, null));
                unsubFinished.countDown();
            })).isTrue();

            releaseSub.countDown();
            assertThat(unsubFinished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(client.activeSubscriptionCount()).isZero();
            assertThat(hub.subscriberCount("/topic/channels/55")).isZero();
        } finally {
            releaseSub.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    void revocationRacingDuringAuthorizationRollsBackSubscription() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        var user = userWithId(60L, "kicked");
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                // Simulate kick revoking membership while initial auth is in flight
                hub.revokeChannelSubscription(99L, 60L);
                return null;
            }
            throw new AccessDeniedException("Membership revoked");
        }).when(authorizer).requireChannelRead(99L, user);

        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false), new SuspensionRegistry(null, null), List.of());
        var client = mockClient("s-race-kick", user, new ArrayList<>());
        hub.register(client);

        assertThatThrownBy(() -> gate.handleSubscribe(
                client, new WsFrame("sub", "k99", "/topic/channels/99", null, null, null)))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(client.activeSubscriptionCount()).isZero();
        assertThat(hub.subscriberCount("/topic/channels/99")).isZero();
    }

    @Test
    void oversizedSubscriptionStringsRejectedAndOnErrorClosesSession() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false), new SuspensionRegistry(null, null), List.of());
        var client = mockClient("s-err", userWithId(70L, "bob"), new ArrayList<>());
        hub.register(client);

        String longId = "i".repeat(WsInboundGate.MAX_SUBSCRIPTION_STRING_LEN + 1);
        assertThatThrownBy(() -> gate.handleSubscribe(
                client, new WsFrame("sub", longId, "/topic/presence", null, null, null)))
                .isInstanceOf(AccessDeniedException.class);

        String longDest = "/topic/channels/1/" + "a".repeat(WsInboundGate.MAX_SUBSCRIPTION_STRING_LEN);
        assertThatThrownBy(() -> gate.handleSubscribe(
                client, new WsFrame("sub", "ok", longDest, null, null, null)))
                .isInstanceOf(AccessDeniedException.class);

        var endpoint = new WsEndpoint(mock(CurrentUser.class), new SuspensionRegistry(null, null),
                hub, gate, JsonMapper.createDefault(), Executors.newVirtualThreadPerTaskExecutor());
        endpoint.onError(client.session(), new RuntimeException("boom"));
        assertThat(hub.liveSessionCount()).isZero();
        verify(client.session()).close(CloseReason.INTERNAL_ERROR);
    }

    @Test
    void revocationReCheckFailsClosedOnUnexpectedRuntimeException() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        var user = userWithId(61L, "kicked-timeout");
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                hub.revokeChannelSubscription(101L, 61L);
                return null;
            }
            throw new RuntimeException("HikariPool-1 connection timeout");
        }).when(authorizer).requireChannelRead(101L, user);

        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false), new SuspensionRegistry(null, null), List.of());
        var client = mockClient("s-race-err", user, new ArrayList<>());
        hub.register(client);

        assertThatThrownBy(() -> gate.handleSubscribe(
                client, new WsFrame("sub", "k101", "/topic/channels/101", null, null, null)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("HikariPool");
        assertThat(client.activeSubscriptionCount()).isZero();
        assertThat(hub.subscriberCount("/topic/channels/101")).isZero();
    }

    @Test
    void serialQueueOverflowEvictsWith1013AndReadIdleSweeperDisconnectsHalfOpenSockets() throws Exception {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch firstStarted = new CountDownLatch(1);
        var user = userWithId(80L, "burst");
        doAnswer(inv -> {
            firstStarted.countDown();
            blocker.await(5, TimeUnit.SECONDS);
            return null;
        }).when(authorizer).requireChannelRead(anyLong(), any());

        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false), new SuspensionRegistry(null, null), List.of());
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var endpoint = new WsEndpoint(mock(CurrentUser.class), new SuspensionRegistry(null, null),
                    hub, gate, JsonMapper.createDefault(), exec);
            var client = mockClient("s-overflow", user, new ArrayList<>());
            hub.register(client);

            // 1st task runs and blocks; next MAX_PENDING_SUB_TASKS (512) fill the sub queue; next overflows -> 1013
            endpoint.onMessage("{\"op\":\"sub\",\"id\":\"s0\",\"dest\":\"/topic/channels/1\"}", client.session());
            assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 1; i <= WsClient.MAX_PENDING_SUB_TASKS; i++) {
                endpoint.onMessage("{\"op\":\"sub\",\"id\":\"s" + i + "\",\"dest\":\"/topic/channels/" + i + "\"}",
                        client.session());
            }
            assertThat(hub.liveSessionCount()).isEqualTo(1);
            endpoint.onMessage("{\"op\":\"sub\",\"id\":\"overflow\",\"dest\":\"/topic/channels/999\"}", client.session());
            assertThat(hub.liveSessionCount()).isZero();
            verify(client.session()).close(WsHub.SLOW_CONSUMER_CLOSE);
        } finally {
            blocker.countDown();
            exec.shutdownNow();
        }

        // Read-idle sweeper disconnects silent sockets even when no write failure occurred
        var quiet = mockClient("s-quiet", userWithId(81L, "quiet"), new ArrayList<>());
        hub.register(quiet);
        assertThat(hub.sweepReadIdleClients(quiet.lastInboundNano() + WsHub.READ_IDLE_TIMEOUT_NANOS - 1)).isZero();
        assertThat(hub.liveSessionCount()).isEqualTo(1);
        assertThat(hub.sweepReadIdleClients(quiet.lastInboundNano() + WsHub.READ_IDLE_TIMEOUT_NANOS + 1)).isEqualTo(1);
        assertThat(hub.liveSessionCount()).isZero();
        verify(quiet.session()).close(WsHub.IDLE_TIMEOUT_CLOSE);
    }

    @Test
    void onOpenRejectsCrossOriginWith1008WithoutRegisteringAndClientUsesWorkerHeartbeatStrategy() throws Exception {
        var hub = new WsHub(JsonMapper.createDefault());
        var gate = new WsInboundGate(hub, mock(WsRoomAuthorizer.class), new RateLimiter(false),
                new SuspensionRegistry(null, null), List.of());
        var endpoint = new WsEndpoint(mock(CurrentUser.class), new SuspensionRegistry(null, null),
                hub, gate, JsonMapper.createDefault(), Executors.newVirtualThreadPerTaskExecutor());

        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("s-xorigin");
        InetAddress publicPeer = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 5});
        var badOriginReq = upgradeReq(publicPeer, "chat.example.test", "https://evil.example.test", null, null);

        endpoint.onOpen(session, badOriginReq);
        verify(session).close(new CloseReason(1008, "Origin not allowed"));
        assertThat(hub.liveSessionCount()).isZero();

        // Source-scan guard: direct fallback honours heartbeatStrategy: 'worker' via Blob Worker
        // and both transports reset missedPongs = 0 on inbound messages.
        String sharedJs = Files.readString(Path.of("src/main/resources/static/js/shared-stomp.js"));
        String workerJs = Files.readString(Path.of("src/main/resources/static/js/ws-shared-worker.js"));
        assertThat(sharedJs).contains("heartbeatStrategy").contains("new Worker(")
                .contains("missedPongs = 0").contains("startHeartbeat(socket)");
        assertThat(workerJs).contains("missedPongs = 0").contains("(ws || wantActive)");
    }

    @Test
    void bearerAndApiKeySocketsHardExpireWithZeroGraceWhileBrowserOidcSocketsRevalidateInPlace() {
        var hub = new WsHub(JsonMapper.createDefault());
        var authorizer = mock(WsRoomAuthorizer.class);
        var gate = new WsInboundGate(hub, authorizer, new RateLimiter(false),
                new SuspensionRegistry(null, null), List.of());

        long now = System.currentTimeMillis();

        // 1. Bearer JWT / API-key socket (httpSessionId == null) hard-expires at exact deadline with zero grace
        WebSocketSession bearerSession = mock(WebSocketSession.class);
        when(bearerSession.getId()).thenReturn("s-bearer-exp");
        when(bearerSession.isOpen()).thenReturn(true);
        var bearerClient = new WsClient(bearerSession, null, Tenant.DEFAULT_TENANT_ID, "default",
                userWithId(90L, "jwtuser"), Instant.now(), now - 1L, null);
        hub.register(bearerClient);

        assertThat(hub.isPastHardExpiry(bearerClient, now)).isTrue();
        assertThatThrownBy(() -> gate.handleSubscribe(
                bearerClient, new WsFrame("sub", "q1", "/topic/presence", null, null, null)))
                .isInstanceOf(UnauthenticatedException.class);
        verify(bearerSession).close(WsHub.TOKEN_EXPIRED_CLOSE);
        assertThat(hub.liveSessionCount()).isZero();

        // 2. API-key socket hard-expires during sweepReadIdleClients with 1008 token_expired
        WebSocketSession apiKeySession = mock(WebSocketSession.class);
        when(apiKeySession.getId()).thenReturn("s-apikey-exp");
        when(apiKeySession.isOpen()).thenReturn(true);
        var apiKeyClient = new WsClient(apiKeySession, null, Tenant.DEFAULT_TENANT_ID, "default",
                userWithId(91L, "apikeyuser"), Instant.now(), now + 5_000L, null);
        hub.register(apiKeyClient);
        assertThat(hub.sweepReadIdleClients(apiKeyClient.lastInboundNano(), now + 4_999L)).isZero();
        assertThat(hub.liveSessionCount()).isEqualTo(1);
        assertThat(hub.sweepReadIdleClients(apiKeyClient.lastInboundNano(), now + 5_000L)).isEqualTo(1);
        verify(apiKeySession).close(WsHub.TOKEN_EXPIRED_CLOSE);
        assertThat(hub.liveSessionCount()).isZero();

        // 3. Browser OIDC socket (httpSessionId != null) revalidates in place ahead of expiry without dropping
        AtomicInteger revalidationCalls = new AtomicInteger();
        hub.setSessionRevalidator(client -> {
            revalidationCalls.incrementAndGet();
            client.extendExpiry(now + 600_000L);
            client.finishRevalidation();
        });
        WebSocketSession browserSession = mock(WebSocketSession.class);
        when(browserSession.getId()).thenReturn("s-browser-ok");
        when(browserSession.isOpen()).thenReturn(true);
        var browserClient = new WsClient(browserSession, null, Tenant.DEFAULT_TENANT_ID, "default",
                userWithId(92L, "browseruser"), Instant.now(), now + 10_000L, "http-sess-1");
        hub.register(browserClient);

        // Within 30s lead window -> revalidation runs and extends lease; socket is NOT closed
        assertThat(hub.isPastHardExpiry(browserClient, now + 10_000L)).isFalse();
        assertThat(hub.sweepReadIdleClients(browserClient.lastInboundNano(), now)).isZero();
        assertThat(revalidationCalls.get()).isEqualTo(1);
        assertThat(browserClient.expiresAtEpochMs()).isEqualTo(now + 600_000L);
        assertThat(hub.liveSessionCount()).isEqualTo(1);
        verify(browserSession, never()).close(any());

        // 4. Browser OIDC socket whose revalidator fails to extend past REVALIDATION_GRACE_MS is hard-closed
        hub.setSessionRevalidator(WsClient::finishRevalidation);
        WebSocketSession browserStaleSession = mock(WebSocketSession.class);
        when(browserStaleSession.getId()).thenReturn("s-browser-stale");
        when(browserStaleSession.isOpen()).thenReturn(true);
        var browserStale = new WsClient(browserStaleSession, null, Tenant.DEFAULT_TENANT_ID, "default",
                userWithId(93L, "staleuser"), Instant.now(), now, "http-sess-2");
        hub.register(browserStale);
        assertThat(hub.sweepReadIdleClients(browserStale.lastInboundNano(), now + WsHub.REVALIDATION_GRACE_MS))
                .isEqualTo(1);
        verify(browserStaleSession).close(WsHub.TOKEN_EXPIRED_CLOSE);
    }

    private static HttpRequest<?> upgradeReq(InetAddress peer, String host, String origin,
                                             String xForwardedHost, String xForwardedProto) {
        return upgradeReq(peer, host, origin, xForwardedHost, xForwardedProto, null);
    }

    private static HttpRequest<?> upgradeReq(InetAddress peer, String host, String origin,
                                             String xForwardedHost, String xForwardedProto,
                                             String xForwardedPort) {
        var req = new SimpleHttpRequest<>(HttpMethod.GET, "/ws", null) {
            @Override
            public InetSocketAddress getRemoteAddress() {
                return new InetSocketAddress(peer, 54321);
            }
        };
        if (host != null) req.header(HttpHeaders.HOST, host);
        if (origin != null) req.header(HttpHeaders.ORIGIN, origin);
        if (xForwardedHost != null) req.header("X-Forwarded-Host", xForwardedHost);
        if (xForwardedProto != null) req.header("X-Forwarded-Proto", xForwardedProto);
        if (xForwardedPort != null) req.header("X-Forwarded-Port", xForwardedPort);
        return req;
    }
}
