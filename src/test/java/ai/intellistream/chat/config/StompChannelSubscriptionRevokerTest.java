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

package ai.intellistream.chat.config;

import ai.intellistream.chat.moderation.SuspendedSessionEvictor;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.simp.user.SimpSession;
import org.springframework.messaging.simp.user.SimpSubscription;
import org.springframework.messaging.simp.user.SimpUser;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The failure mode a page-reload test cannot see.
 *
 * <p>STOMP SUBSCRIBE is authorised once, when the frame arrives, and the broker never re-checks. So
 * a user with an open socket who is removed from a private channel keeps receiving everything
 * broadcast to it — evicting the access cache stops them subscribing <em>again</em> and does nothing
 * about the subscription they already hold. Reloading the page is exactly the thing that hides this,
 * which is why it is asserted here at the frame level.
 */
class StompChannelSubscriptionRevokerTest {

    private static final long ALICE = 1L;
    private static final long BOB = 2L;

    private final SimpUserRegistry registry = mock(SimpUserRegistry.class);
    private final MessageChannel inbound = mock(MessageChannel.class);
    private final SuspendedSessionEvictor sessions = new SuspendedSessionEvictor();
    private final StompChannelSubscriptionRevoker revoker =
            new StompChannelSubscriptionRevoker(registry, inbound, sessions);

    /** Register a live socket with the evictor the way the real CONNECT path does. */
    private void openSession(String sessionId, long userId) {
        var socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn(sessionId);
        try {
            sessions.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(socket);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        sessions.bind(sessionId, userId);
    }

    private static SimpSubscription subscription(String id, String destination) {
        var sub = mock(SimpSubscription.class);
        when(sub.getId()).thenReturn(id);
        when(sub.getDestination()).thenReturn(destination);
        return sub;
    }

    private void registryHolds(String sessionId, SimpSubscription... subscriptions) {
        registryHoldsAcross(session(sessionId, subscriptions));
    }

    private static SimpSession session(String sessionId, SimpSubscription... subscriptions) {
        var session = mock(SimpSession.class);
        when(session.getId()).thenReturn(sessionId);
        when(session.getSubscriptions()).thenReturn(Set.of(subscriptions));
        return session;
    }

    /** One {@link SimpUser} per session — enough for these tests, and it is the sessions that matter. */
    private void registryHoldsAcross(SimpSession... sessions) {
        var users = new java.util.LinkedHashSet<SimpUser>();
        for (var session : sessions) {
            var user = mock(SimpUser.class);
            when(user.getSessions()).thenReturn(Set.of(session));
            users.add(user);
        }
        when(registry.getUsers()).thenReturn(users);
    }

    private List<Message<?>> sentFrames() {
        var captor = ArgumentCaptor.<Message<?>>captor();
        verify(inbound, org.mockito.Mockito.atLeast(0)).send(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void revokesTheChannelTopicAndItsTypingSibling() {
        openSession("s1", ALICE);
        registryHolds("s1",
                subscription("sub-1", "/topic/channels/42"),
                subscription("sub-2", "/topic/channels/42/typing"));

        revoker.revoke(42L, ALICE);

        var frames = sentFrames();
        assertThat(frames).hasSize(2);
        assertThat(frames).allSatisfy(frame -> {
            var accessor = StompHeaderAccessor.wrap(frame);
            assertThat(accessor.getCommand()).isEqualTo(StompCommand.UNSUBSCRIBE);
            assertThat(accessor.getSessionId()).isEqualTo("s1");
        });
        assertThat(frames).extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactlyInAnyOrder("sub-1", "sub-2");
    }

    @Test
    void leavesEveryOtherSubscriptionAlone() {
        openSession("s1", ALICE);
        registryHolds("s1",
                subscription("keep-1", "/topic/channels/7"),
                subscription("keep-2", "/topic/conversations/42"),
                subscription("keep-3", "/topic/presence"),
                subscription("kill-1", "/topic/channels/42"));

        revoker.revoke(42L, ALICE);

        // The point of unsubscribing rather than closing the socket: the user keeps their DMs, their
        // other channels and their presence feed.
        assertThat(sentFrames())
                .extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactly("kill-1");
    }

    @Test
    void doesNotTouchAnotherUsersSubscriptionToTheSameChannel() {
        openSession("s-bob", BOB);
        registryHolds("s-bob", subscription("bobs-sub", "/topic/channels/42"));

        // Alice left; Bob is still in the channel and his session id is not one of hers. The
        // registry alone cannot tell them apart — SimpUser.getName() is the security principal's
        // name, which is not the domain username — so the session-id map is what makes this safe.
        revoker.revoke(42L, ALICE);

        verify(inbound, never()).send(any());
    }

    @Test
    void aUserWithNothingOpenIsANoOp() {
        revoker.revoke(42L, ALICE);

        verify(registry, never()).getUsers();
        verify(inbound, never()).send(any());
    }

    // ------------------------------------------------------------------------------ revokeAll
    // A destroyed channel has no membership left to enumerate, so this one sweeps every session.

    @Test
    void revokeAllTakesEverySessionsSubscriptionToTheDestroyedChannel() {
        // Bob is the interesting one: he never joined, and a PUBLIC channel's topic is subscribable
        // by anyone because SUBSCRIBE goes through requireMember, which short-circuits for PUBLIC.
        // Looping over the membership instead would leave exactly his subscription behind.
        openSession("s-alice", ALICE);
        openSession("s-bob", BOB);
        registryHoldsAcross(
                session("s-alice", subscription("a-1", "/topic/channels/42")),
                session("s-bob", subscription("b-1", "/topic/channels/42"),
                        subscription("b-2", "/topic/channels/42/typing")));

        revoker.revokeAll(42L);

        assertThat(sentFrames())
                .extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactlyInAnyOrder("a-1", "b-1", "b-2");
    }

    @Test
    void revokeAllLeavesEveryOtherDestinationAlone() {
        openSession("s1", ALICE);
        registryHolds("s1",
                subscription("keep-1", "/topic/channels/7"),
                subscription("keep-2", "/topic/conversations/42"),
                subscription("keep-3", "/topic/users"),
                subscription("keep-4", "/topic/channels/420"),
                subscription("kill-1", "/topic/channels/42"));

        revoker.revokeAll(42L);

        // Same equality-or-slash rule as the per-user sweep, so channel 42 does not take 420 with
        // it, and the socket keeps everything that is not about the destroyed channel.
        assertThat(sentFrames())
                .extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactly("kill-1");
    }

    @Test
    void revokeAllOnAChannelNobodyIsWatchingIsANoOp() {
        when(registry.getUsers()).thenReturn(Set.of());

        revoker.revokeAll(42L);

        verify(inbound, never()).send(any());
    }

    @Test
    void channelIdPrefixesDoNotCollide() {
        openSession("s1", ALICE);
        registryHolds("s1",
                subscription("other", "/topic/channels/420"),
                subscription("mine", "/topic/channels/42"));

        // "/topic/channels/42" must not match channel 420. A bare startsWith on the topic would.
        revoker.revoke(42L, ALICE);

        assertThat(sentFrames())
                .extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactly("mine");
    }

    @Test
    void usesDirectUserRegistryLookupWithoutScanningAllUsersWhenUsernameIsBound() {
        var socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("s1");
        try {
            sessions.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(socket);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        sessions.bind("s1", ALICE, "alice");

        var simpSession = session("s1", subscription("sub-1", "/topic/channels/42"));
        var simpUser = mock(SimpUser.class);
        when(simpUser.getSessions()).thenReturn(Set.of(simpSession));
        when(registry.getUser("alice")).thenReturn(simpUser);

        revoker.revoke(42L, ALICE);

        assertThat(sentFrames())
                .extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactly("sub-1");
        // O(1) path: never walked the whole workspace registry.
        verify(registry, never()).getUsers();
    }

    @Test
    void revokesSessionsAcrossRenamedHandlesAndUnmatchedPrincipalFallback() {
        // s1 connected before handle rename ("alice"), s2 connected after ("alice2"),
        // s3 was bound with legacy 2-arg bind (no username recorded) and lives under another SimpUser.
        for (var sid : List.of("s1", "s2", "s3")) {
            var socket = mock(WebSocketSession.class);
            when(socket.getId()).thenReturn(sid);
            try {
                sessions.decorate(mock(WebSocketHandler.class)).afterConnectionEstablished(socket);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        sessions.bind("s1", ALICE, "alice");
        sessions.bind("s2", ALICE, "alice2");
        sessions.bind("s3", ALICE);

        var oldSess = session("s1", subscription("sub-old", "/topic/channels/42"));
        var newSess = session("s2", subscription("sub-new", "/topic/channels/42"));
        var legacySess = session("s3", subscription("sub-legacy", "/topic/channels/42"));
        var oldUser = mock(SimpUser.class);
        when(oldUser.getSessions()).thenReturn(Set.of(oldSess));
        var newUser = mock(SimpUser.class);
        when(newUser.getSessions()).thenReturn(Set.of(newSess));
        var legacyUser = mock(SimpUser.class);
        when(legacyUser.getSessions()).thenReturn(Set.of(legacySess));

        when(registry.getUser("alice")).thenReturn(oldUser);
        when(registry.getUser("alice2")).thenReturn(newUser);
        when(registry.getUsers()).thenReturn(Set.of(oldUser, newUser, legacyUser));

        revoker.revoke(42L, ALICE);

        assertThat(sentFrames())
                .extracting(f -> SimpMessageHeaderAccessor.getSubscriptionId(f.getHeaders()))
                .containsExactlyInAnyOrder("sub-old", "sub-new", "sub-legacy");
    }
}
