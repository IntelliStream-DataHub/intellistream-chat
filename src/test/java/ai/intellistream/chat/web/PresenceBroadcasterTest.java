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

import ai.intellistream.chat.domain.PresenceKind;
import ai.intellistream.chat.web.dto.PresenceDto;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PresenceBroadcasterTest {

    @Test
    void singleUpdateFlushesAsPlainDto() {
        var broker = mock(SimpMessagingTemplate.class);
        var broadcaster = new PresenceBroadcaster(broker, 5000L);
        try {
            var alice = new PresenceDto("alice", true, PresenceKind.ACTIVE, null, null, null);
            broadcaster.publish(alice);
            broadcaster.flush();

            verify(broker, times(1)).convertAndSend("/topic/presence", alice);
        } finally {
            broadcaster.shutdown();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiUserBurstCoalescesAndDeduplicatesByUsername() {
        var broker = mock(SimpMessagingTemplate.class);
        var broadcaster = new PresenceBroadcaster(broker, 5000L);
        try {
            var aliceOld = new PresenceDto("alice", true, PresenceKind.ACTIVE, null, null, null);
            var aliceNew = new PresenceDto("alice", false, PresenceKind.AWAY, null, null, null);
            var bob = new PresenceDto("bob", false, PresenceKind.OFFLINE, null, null, null);

            broadcaster.publish(aliceOld);
            broadcaster.publish(bob);
            broadcaster.publish(aliceNew);
            broadcaster.flush();

            var captor = ArgumentCaptor.forClass(Object.class);
            verify(broker, times(1)).convertAndSend(eq("/topic/presence"), captor.capture());
            assertThat(captor.getValue()).isInstanceOf(List.class);
            var batch = (List<PresenceDto>) captor.getValue();
            assertThat(batch).containsExactlyInAnyOrder(aliceNew, bob);
        } finally {
            broadcaster.shutdown();
        }
    }

    @Test
    void immediateModeSendsDirectlyWithoutBuffering() {
        var broker = mock(SimpMessagingTemplate.class);
        var broadcaster = PresenceBroadcaster.immediate(broker);
        var alice = new PresenceDto("alice", true, PresenceKind.ACTIVE, null, null, null);
        broadcaster.publish(alice);

        verify(broker, times(1)).convertAndSend("/topic/presence", alice);
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishAllChunksLargeBurstsAtMaxBatchAndSurvivesShutdown() {
        var broker = mock(SimpMessagingTemplate.class);
        var broadcaster = new PresenceBroadcaster(broker, 5000L);
        var many = new java.util.ArrayList<PresenceDto>();
        for (int i = 0; i < PresenceBroadcaster.MAX_BATCH + 25; i++) {
            many.add(new PresenceDto("user-" + i, true, PresenceKind.AWAY, null, null, null));
        }
        broadcaster.publishAll(many);
        broadcaster.flush();

        var captor = ArgumentCaptor.forClass(Object.class);
        verify(broker, times(2)).convertAndSend(eq("/topic/presence"), captor.capture());
        var batches = captor.getAllValues();
        assertThat((List<PresenceDto>) batches.get(0)).hasSize(PresenceBroadcaster.MAX_BATCH);
        assertThat((List<PresenceDto>) batches.get(1)).hasSize(25);

        // Publishing after shutdown must not throw RejectedExecutionException.
        broadcaster.shutdown();
        broadcaster.publish(new PresenceDto("late", false, PresenceKind.OFFLINE, null, null, null));
    }
}
