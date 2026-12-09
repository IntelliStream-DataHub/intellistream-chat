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

package ai.intellistream.chat.web;

import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.service.ChannelAccessCache;
import ai.intellistream.chat.service.PresenceTracker;
import ai.intellistream.chat.web.dto.ChannelEvent;
import ai.intellistream.chat.web.dto.MessageDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ChannelAlertPublisher} and {@link ChannelAccessCache#memberUsernames}:
 * verifies online-only fan-out, author exclusion, primary-DB transaction routing, immediate
 * revocation on kick/leave, and resistance to pre-eviction racing cache fills.
 */
class ChannelAlertPublisherTest {

    private ChannelAccessCache cache;
    private ChannelMemberRepository memberRepo;
    private PresenceTracker presence;
    private SimpMessagingTemplate broker;
    private List<Boolean> txReadOnlyFlags;
    private PlatformTransactionManager txManager;
    private ChannelAlertPublisher publisher;

    @BeforeEach
    void setUp() {
        cache = new ChannelAccessCache(60, 10_000);
        memberRepo = mock(ChannelMemberRepository.class);
        presence = new PresenceTracker();
        broker = mock(SimpMessagingTemplate.class);
        txReadOnlyFlags = new ArrayList<>();
        txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                txReadOnlyFlags.add(definition.isReadOnly());
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {}

            @Override
            public void rollback(TransactionStatus status) {}
        };
        publisher = new ChannelAlertPublisher(cache, memberRepo, presence, broker, txManager, Runnable::run);
    }

    private static MessageDto sampleMessage(long channelId, long id, String author, String body) {
        return new MessageDto(id, channelId, null, author, author, false, 0L,
                body, "<p>" + body + "</p>", Instant.now(), null,
                List.of(), List.of(), 0L, List.of(), null, List.of(), null, null, null);
    }

    @Test
    void deliversOnlyToOnlineMembersSkippingAuthorAndLoadsOnPrimary() {
        presence.connect("alice", "s1");
        presence.connect("bob", "s2");
        // carol is offline; dave is online but not in channel 42
        presence.connect("dave", "s3");
        when(memberRepo.findUsernamesByChannelId(42L)).thenReturn(List.of("alice", "bob", "carol"));

        publisher.alertMessage(sampleMessage(42L, 100L, "alice", "hello @bob"));

        verify(broker, times(1)).convertAndSendToUser(eq("bob"), eq("/queue/channel-alerts"), any(Map.class));
        verify(broker, never()).convertAndSendToUser(eq("alice"), eq("/queue/channel-alerts"), any());
        verify(broker, never()).convertAndSendToUser(eq("carol"), eq("/queue/channel-alerts"), any());
        verify(broker, never()).convertAndSendToUser(eq("dave"), eq("/queue/channel-alerts"), any());
        // Must have used a non-readOnly transaction (primary DB) to load membership.
        assertThat(txReadOnlyFlags).containsExactly(false);
    }

    @Test
    void kickedMemberStopsReceivingPrivateChannelAlertsImmediately() {
        presence.connect("alice", "s1");
        presence.connect("bob", "s2");
        presence.connect("carol", "s3");
        when(memberRepo.findUsernamesByChannelId(7L)).thenReturn(List.of("alice", "bob", "carol"));

        // First message populates cache with {alice, bob, carol}.
        publisher.alertMessage(sampleMessage(7L, 1L, "alice", "before kick"));
        verify(broker, times(1)).convertAndSendToUser(eq("bob"), eq("/queue/channel-alerts"), any(Map.class));
        verify(broker, times(1)).convertAndSendToUser(eq("carol"), eq("/queue/channel-alerts"), any(Map.class));

        // Bob is kicked: DB updated + cache evicted.
        when(memberRepo.findUsernamesByChannelId(7L)).thenReturn(List.of("alice", "carol"));
        cache.evictMember(7L, 22L);

        // Next message must NOT reach bob.
        publisher.alertMessage(sampleMessage(7L, 2L, "alice", "secret after kick"));
        verify(broker, times(1)).convertAndSendToUser(eq("bob"), eq("/queue/channel-alerts"), any(Map.class));
        verify(broker, times(2)).convertAndSendToUser(eq("carol"), eq("/queue/channel-alerts"), any(Map.class));
    }

    @Test
    void preEvictionRacingLoadCannotReCacheKickedMember() throws Exception {
        var enteredLoader = new CountDownLatch(1);
        var releaseLoader = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var staleLoad = pool.submit(() -> cache.memberUsernames(99L, id -> {
                enteredLoader.countDown();
                try {
                    releaseLoader.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Set.of("alice", "kicked-bob");
            }));

            assertThat(enteredLoader.await(5, TimeUnit.SECONDS)).isTrue();
            // Eviction occurs while the stale load is still in flight.
            cache.evictMember(99L, 55L);
            releaseLoader.countDown();
            staleLoad.get(5, TimeUnit.SECONDS);

            // Subsequent lookup must NOT see the stale {alice, kicked-bob} result cached.
            var reloaded = new AtomicBoolean(false);
            var fresh = cache.memberUsernames(99L, id -> {
                reloaded.set(true);
                return Set.of("alice");
            });
            assertThat(reloaded.get()).isTrue();
            assertThat(fresh).containsExactly("alice");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void channelDeletedUsesSnapshotMembersAfterChannelRowIsGone() {
        presence.connect("alice", "s1");
        presence.connect("bob", "s2");
        when(memberRepo.findUsernamesByChannelId(12L)).thenReturn(List.of("alice", "bob", "offline-user"));

        var snapshot = publisher.snapshotMembers(12L);
        assertThat(txReadOnlyFlags).containsExactly(false);

        // Simulate channel row deleted (repo now empty).
        when(memberRepo.findUsernamesByChannelId(12L)).thenReturn(List.of());
        cache.evictChannel(12L);

        var event = ChannelEvent.deleted(12L);
        publisher.alertChannelEvent(12L, event, snapshot);

        verify(broker).convertAndSendToUser("alice", "/queue/channel-alerts", event);
        verify(broker).convertAndSendToUser("bob", "/queue/channel-alerts", event);
        verify(broker, never()).convertAndSendToUser(eq("offline-user"), eq("/queue/channel-alerts"), any());
    }

    @Test
    void preSerializesAlertJsonOnceAndSendsRawJsonObjectNotBase64ThroughRealTemplate() {
        var spyMapper = org.mockito.Mockito.spy(tools.jackson.databind.json.JsonMapper.builder().build());
        var sentMessages = new ArrayList<org.springframework.messaging.Message<?>>();
        org.springframework.messaging.MessageChannel channel = (msg, timeout) -> {
            sentMessages.add(msg);
            return true;
        };
        var realBroker = new SimpMessagingTemplate(channel);
        realBroker.setMessageConverter(new org.springframework.messaging.converter.CompositeMessageConverter(
                List.of(
                        new org.springframework.messaging.converter.StringMessageConverter(),
                        new org.springframework.messaging.converter.ByteArrayMessageConverter(),
                        new org.springframework.messaging.converter.JacksonJsonMessageConverter())));

        var preEncodingPublisher = new ChannelAlertPublisher(
                cache, memberRepo, presence, realBroker, spyMapper, txManager, Runnable::run);
        presence.connect("alice", "s1");
        presence.connect("bob", "s2");
        presence.connect("carol", "s3");
        presence.connect("dave", "s4");
        when(memberRepo.findUsernamesByChannelId(55L))
                .thenReturn(List.of("alice", "bob", "carol", "dave"));

        preEncodingPublisher.alertMessage(sampleMessage(55L, 777L, "alice", "broadcast once"));

        verify(spyMapper, times(1)).writeValueAsBytes(any());
        assertThat(sentMessages).hasSize(3);
        var destinations = sentMessages.stream()
                .map(m -> (String) m.getHeaders().get(
                        org.springframework.messaging.simp.SimpMessageHeaderAccessor.DESTINATION_HEADER))
                .toList();
        assertThat(destinations).containsExactlyInAnyOrder(
                "/user/bob/queue/channel-alerts",
                "/user/carol/queue/channel-alerts",
                "/user/dave/queue/channel-alerts");
        for (var msg : sentMessages) {
            assertThat(msg.getPayload()).isInstanceOf(byte[].class);
            var json = new String((byte[]) msg.getPayload(), java.nio.charset.StandardCharsets.UTF_8);
            var tree = spyMapper.readTree(json);
            assertThat(tree.isObject()).as("payload must be a JSON object, not a Base64 string: %s", json).isTrue();
            assertThat(tree.get("type").asString()).isEqualTo("created");
            assertThat(tree.get("preview").asString()).isEqualTo("broadcast once");
        }
    }
}
