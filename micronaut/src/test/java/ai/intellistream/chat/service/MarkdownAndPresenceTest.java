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

import ai.intellistream.chat.domain.PresenceKind;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.web.dto.PresenceDto;
import ai.intellistream.chat.ws.PresenceBroadcaster;
import ai.intellistream.chat.ws.PresenceSweepScheduler;
import ai.intellistream.chat.ws.PresenceWsAppHandler;
import ai.intellistream.chat.ws.WsClient;
import ai.intellistream.chat.ws.WsHub;
import ai.intellistream.chat.ws.WsLogoutEventListener;
import io.micronaut.json.JsonMapper;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.event.LogoutEvent;
import io.micronaut.websocket.CloseReason;
import io.micronaut.websocket.WebSocketSession;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarkdownAndPresenceTest {

    @Test
    void markdownRendererSanitizesXssBlocksForgedMentionsKeepsMermaidAndDecoratesMentions() {
        var mentions = new MentionService(null, null, new PresenceTracker(), null, null);
        var renderer = new MarkdownRenderer(mentions);

        // Plain-text fast path
        assertThat(renderer.render("Hello world", Set.of())).isEqualTo("<p>Hello world</p>");

        // XSS stripped + links hardened
        String xss = renderer.render("Hello <script>alert(1)</script> [click](https://example.test)", Set.of());
        assertThat(xss).doesNotContain("<script>").contains("rel=\"noopener noreferrer nofollow\"").contains("target=\"_blank\"");

        // Raw HTML <span class="mention"> spoofing stripped (N29)
        String spoof = renderer.render("<span class=\"mention\" data-username=\"admin\">@admin</span>", Set.of());
        assertThat(spoof).doesNotContain("data-username");

        // Fenced language-mermaid survives while arbitrary classes are stripped
        String mermaid = renderer.render("```mermaid\ngraph TD\nA-->B\n```", Set.of());
        assertThat(mermaid).contains("class=\"language-mermaid\"");
        String badClass = renderer.render("<code class=\"evil-modal language-java\">x</code>", Set.of());
        assertThat(badClass).contains("language-java").doesNotContain("evil-modal");

        // Known user mentions & broadcast mentions decorated outside code blocks only (N21)
        String mentioned = renderer.render("Hi @alice and @channel, ignore `@alice`", Set.of("alice"));
        assertThat(mentioned).contains("<span class=\"mention\" data-username=\"alice\">@alice</span>");
        assertThat(mentioned).contains("<span class=\"mention mention-broadcast\" data-mention=\"channel\"");
        assertThat(mentioned).contains("<code>@alice</code>");
    }

    @Test
    void presenceTrackerHandlesMultiTabEdgesAndIdleThresholds() {
        long t = Tenant.DEFAULT_TENANT_ID;
        var tracker = new PresenceTracker();
        Instant t0 = Instant.parse("2026-12-21T12:00:00Z");

        assertThat(tracker.connect(t, 1L, "alice", "s1", t0)).isTrue();
        assertThat(tracker.connect(t, 1L, "alice", "s2", t0)).isFalse();
        assertThat(tracker.isOnline(t, "alice")).isTrue();
        assertThat(tracker.isIdle(t, "alice", Duration.ofMinutes(1), t0.plusSeconds(30))).isFalse();
        assertThat(tracker.isIdle(t, "alice", Duration.ofMinutes(1), t0.plusSeconds(61))).isTrue();

        tracker.noteActivity(1L, t0.plusSeconds(60));
        assertThat(tracker.isIdle(t, "alice", Duration.ofMinutes(1), t0.plusSeconds(90))).isFalse();

        assertThat(tracker.disconnect(t, 1L, "alice", "s1")).isFalse();
        assertThat(tracker.isOnline(t, "alice")).isTrue();
        // Same username in a second tenant is tracked independently
        long t2 = 2L;
        assertThat(tracker.isOnline(t2, "alice")).isFalse();
        assertThat(tracker.connect(t2, 2L, "alice", "s-t2", t0)).isTrue();
        assertThat(tracker.isOnline(t2, "alice")).isTrue();

        assertThat(tracker.disconnect(t, 1L, "alice", "s2")).isTrue();
        assertThat(tracker.isOnline(t, "alice")).isFalse();
        assertThat(tracker.isOnline(t2, "alice")).isTrue();
        assertThat(tracker.disconnect(t2, 2L, "alice", "s-t2")).isTrue();
        assertThat(tracker.isOnline(t2, "alice")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void awaySweepReturnToActiveBatchingRequeueAndLogoutTeardownWorkEndToEnd() throws Exception {
        long t = Tenant.DEFAULT_TENANT_ID;
        var tracker = new PresenceTracker();
        var hub = new WsHub(JsonMapper.createDefault(), tracker);
        var presenceService = mock(PresenceService.class);
        when(presenceService.awayThreshold()).thenReturn(Duration.ofMinutes(1));
        var broadcaster = new PresenceBroadcaster(hub, presenceService);

        var base = User.createNew(t, "sub-p", "alice", "alice@example.test", true, "Alice", false);
        var alice = new User(1L, t, base.subject(), base.username(), base.email(), base.emailVerified(),
                base.displayName(), base.createdAt(), base.theme(), base.tutorialDismissed(),
                base.zoneId(), base.oidcZoneId(), base.detectedZoneId(), base.hourCycle(), base.dateStyle(),
                base.zonePromptDismissed(), base.notifyDefault(), base.notifyDmDefault(),
                base.emailNotifyEnabled(), base.emailNotifyDelayMinutes(), base.emailNotifyRepeatMinutes(),
                base.avatarStorageKey(), base.avatarContentType(), base.avatarUpdatedAt(),
                base.lastActiveAt(), base.admin(), base.suspendedAt(), base.suspendedBy(), base.suspensionNote());

        List<String> sent = new ArrayList<>();
        WebSocketSession watcherSession = mock(WebSocketSession.class);
        when(watcherSession.getId()).thenReturn("s-watch");
        when(watcherSession.isOpen()).thenReturn(true);
        when(watcherSession.sendAsync(anyString())).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(inv.getArgument(0));
        });
        var watcher = new WsClient(watcherSession, null, alice, Instant.now().minusSeconds(120));
        hub.register(watcher);
        hub.subscribe(watcher, "p", "/topic/presence");

        // 1. Away sweep detects idle user and publishes AWAY via batched broadcaster
        AtomicBoolean failNextFlush = new AtomicBoolean(false);
        when(presenceService.presenceFor(eq(t), any(Collection.class))).thenAnswer(inv -> {
            if (failNextFlush.compareAndSet(true, false)) {
                throw new RuntimeException("transient DB hiccup");
            }
            Collection<String> names = inv.getArgument(1);
            List<PresenceDto> out = new ArrayList<>(names.size());
            Instant now = Instant.now();
            for (String n : names) {
                boolean idle = tracker.isIdle(t, n, Duration.ofMinutes(1), now);
                PresenceKind kind = !tracker.isOnline(t, n) ? PresenceKind.OFFLINE
                        : idle ? PresenceKind.AWAY : PresenceKind.ACTIVE;
                out.add(new PresenceDto(n, kind == PresenceKind.ACTIVE, kind, null, null, null));
            }
            return out;
        });

        var sweeper = new PresenceSweepScheduler(tracker, presenceService, broadcaster);
        sweeper.sweep();
        broadcaster.flush();
        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst()).contains("[{\"username\":\"alice\"").contains("\"kind\":\"AWAY\"")
                .contains("\"online\":false").doesNotContain("\"manual\"");
        sent.clear();

        // 2. Second device connects while first was AWAY -> sweep announces return to ACTIVE!
        tracker.connect(t, 1L, "alice", "s-second-device", Instant.now());
        sweeper.sweep();
        broadcaster.flush();
        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst()).contains("\"kind\":\"ACTIVE\"").contains("\"online\":true");
        sent.clear();
        tracker.disconnect(t, 1L, "alice", "s-second-device");

        // 3. Activity ping on an idle user enqueues username on broadcaster (pure in-memory, zero JDBC)
        tracker.noteActivity(1L, Instant.now().minusSeconds(120));
        var handler = new PresenceWsAppHandler(tracker, presenceService, broadcaster, sweeper, new RateLimiter(true));
        handler.handle(watcher, PresenceWsAppHandler.DEST_ACTIVITY, null);
        // Transient DB failure during flush re-queues the batch and delivers it on the next flush
        failNextFlush.set(true);
        broadcaster.flush();
        assertThat(sent).isEmpty();
        broadcaster.flush();
        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst()).contains("\"kind\":\"ACTIVE\"").contains("\"online\":true");
        sent.clear();

        // 4. Batching: 250 distinct users in one 500ms window emit ceil(250/200) == 2 array frames
        for (int i = 0; i < 250; i++) {
            broadcaster.publish(t, "user-" + i);
        }
        broadcaster.flush();
        assertThat(sent).hasSize(2);
        sent.clear();

        // 5. LogoutEvent handles BOTH browser `sub` lookup AND swallows transient DB errors without failing sign-out
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            UserRepository throwingRepo = mock(UserRepository.class);
            CountDownLatch throwingCalled = new CountDownLatch(1);
            when(throwingRepo.findAllBySubject("sub-p")).thenAnswer(inv -> {
                throwingCalled.countDown();
                throw new RuntimeException("Hikari timeout");
            });
            var resilientListener = new WsLogoutEventListener(hub, throwingRepo, exec);
            Authentication browserAuth = Authentication.build("alice", List.of("ROLE_USER"), Map.of("sub", "sub-p"));
            // Must NOT throw even when repository fails
            resilientListener.onLogout(new LogoutEvent(browserAuth, null, null));
            assertThat(throwingCalled.await(5, TimeUnit.SECONDS)).isTrue();

            UserRepository workingRepo = mock(UserRepository.class);
            when(workingRepo.findAllBySubject("sub-p")).thenReturn(List.of(alice));
            CountDownLatch offlineFired = new CountDownLatch(1);
            AtomicReference<String> offlineUser = new AtomicReference<>();
            hub.setOfflineListener(c -> {
                offlineUser.set(c.username());
                offlineFired.countDown();
            });
            var logoutListener = new WsLogoutEventListener(hub, workingRepo, exec);
            logoutListener.onLogout(new LogoutEvent(browserAuth, null, null));
            assertThat(offlineFired.await(5, TimeUnit.SECONDS)).isTrue();
            verify(watcherSession, org.mockito.Mockito.timeout(2000)).close(CloseReason.NORMAL);
            assertThat(tracker.isOnline(t, "alice")).isFalse();
            assertThat(offlineUser.get()).isEqualTo("alice");
        } finally {
            exec.shutdownNow();
        }
    }
}
