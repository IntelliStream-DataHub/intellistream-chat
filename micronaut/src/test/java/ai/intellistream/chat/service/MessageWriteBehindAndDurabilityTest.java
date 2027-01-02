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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.ChatWsAppHandler;
import ai.intellistream.chat.ws.WsClient;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.websocket.WebSocketSession;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MessageWriteBehindAndDurabilityTest {

    @Test
    void durabilityRunsFailureCallbackOnDeferredAndImmediateFailure() {
        var deferred = new Durability();
        var committed = new AtomicInteger();
        var failed = new AtomicInteger();
        deferred.whenDurable(committed::incrementAndGet);
        deferred.whenFailed(failed::incrementAndGet);
        deferred.failed();
        deferred.committed(); // ignored once FAILED
        assertThat(committed.get()).isZero();
        assertThat(failed.get()).isEqualTo(1);

        // Registering whenFailed AFTER failed() fires immediately
        var lateFailure = new AtomicInteger();
        deferred.whenFailed(lateFailure::incrementAndGet);
        assertThat(lateFailure.get()).isEqualTo(1);

        // Committed durability never runs failure callbacks
        var ok = new Durability();
        var okFailed = new AtomicInteger();
        ok.whenFailed(okFailed::incrementAndGet);
        ok.committed();
        ok.failed();
        ok.whenFailed(okFailed::incrementAndGet);
        assertThat(okFailed.get()).isZero();
    }

    @Test
    void gracefulStopDoesNotInterruptInFlightFlushAndPersistsQueuedRows() throws Exception {
        var enteredGetConnection = new CountDownLatch(1);
        var releaseGetConnection = new CountDownLatch(1);
        var interruptedDuringAcquire = new AtomicBoolean(false);
        var committedCallback = new CountDownLatch(1);

        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeBatch()).thenReturn(new int[]{1});

        var ds = mock(DataSource.class);
        when(ds.getConnection()).thenAnswer(inv -> {
            enteredGetConnection.countDown();
            try {
                // Simulate Hikari pool wait during shutdown; interrupt would throw InterruptedException here
                releaseGetConnection.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interruptedDuringAcquire.set(true);
                Thread.currentThread().interrupt();
                throw new SQLException("Interrupted waiting for connection", e);
            }
            if (Thread.currentThread().isInterrupted()) {
                interruptedDuringAcquire.set(true);
            }
            return conn;
        });

        var wb = new MessageWriteBehind(ds, MessageIndexHook.NOOP, true, 16, 5, 1024, 64, 1, 1);
        wb.start();

        var durability = new Durability();
        durability.whenDurable(committedCallback::countDown);
        var pending = new MessageWriteBehind.PendingMessage(
                101L, Tenant.DEFAULT_TENANT_ID, 7L, 42L, "alice", "hello", Instant.now(), null, durability);
        assertThat(wb.enqueue(pending)).isTrue();
        assertThat(enteredGetConnection.await(5, TimeUnit.SECONDS)).isTrue();

        var stopDone = new CountDownLatch(1);
        var stopper = new Thread(() -> {
            wb.stop();
            stopDone.countDown();
        }, "test-stopper");
        stopper.start();

        // Wait deterministically until stop() is parked in joinAllGracefully(flusher)
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (stopper.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < waitDeadline) {
            Thread.onSpinWait();
        }
        assertThat(stopper.getState()).isEqualTo(Thread.State.TIMED_WAITING);
        releaseGetConnection.countDown();

        assertThat(stopDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interruptedDuringAcquire.get()).isFalse();
        assertThat(wb.stats().written()).isEqualTo(1);
        assertThat(wb.stats().failedRows()).isZero();
        // shutdownBroadcasters() awaited queued committed() callbacks before stop() returned
        assertThat(committedCallback.getCount()).isZero();
    }

    @Test
    void singleRowRetryCommitsExplicitlyWhenAutoCommitIsFalse() throws Exception {
        var batchConn = mock(Connection.class);
        var batchPs = mock(PreparedStatement.class);
        when(batchConn.getAutoCommit()).thenReturn(false);
        when(batchConn.prepareStatement(anyString())).thenReturn(batchPs);
        when(batchPs.executeBatch()).thenThrow(new SQLException("batch boom"));

        var retryConn = mock(Connection.class);
        var retryPs = mock(PreparedStatement.class);
        when(retryConn.getAutoCommit()).thenReturn(false);
        when(retryConn.prepareStatement(anyString())).thenReturn(retryPs);
        when(retryPs.executeUpdate()).thenReturn(1);

        var ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(batchConn, retryConn);

        var wb = new MessageWriteBehind(ds, MessageIndexHook.NOOP, true, 16, 5, 1024, 64, 1, 1);
        wb.start();
        var committed = new CountDownLatch(1);
        var durability = new Durability();
        durability.whenDurable(committed::countDown);
        assertThat(wb.enqueue(new MessageWriteBehind.PendingMessage(
                202L, Tenant.DEFAULT_TENANT_ID, 7L, 42L, "alice", "retry me", Instant.now(), null, durability))).isTrue();

        assertThat(committed.await(5, TimeUnit.SECONDS)).isTrue();
        wb.stop();

        verify(batchConn).rollback();
        verify(retryConn).commit();
        assertThat(wb.stats().written()).isEqualTo(1);
        assertThat(wb.stats().failedRows()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void wsSendFailureDeliversNoticeWithClientIdToSender() {
        long t = Tenant.DEFAULT_TENANT_ID;
        var user = new User(42L, t, "sub-42", "alice", "alice@example.test", true, "Alice", Instant.now(),
                "default", false, null, null, null, HourCycle.AUTO, DateStyle.AUTO, false,
                NotificationLevel.MENTIONS, NotificationLevel.ALL, true, null, null,
                null, null, null, null, false, null, null, null);
        var channel = new Channel(7L, t, "general", "General", null, ChannelType.PUBLIC, 42L,
                Instant.now(), null, null, null);

        var channelService = mock(ChannelService.class);
        var messageService = mock(MessageService.class);
        var markdown = mock(MarkdownRenderer.class);
        var wsHub = mock(WsHub.class);
        var rateLimiter = new RateLimiter(true);
        var mentionService = mock(MentionService.class);
        var channelAlerts = mock(ChannelAlertPublisher.class);

        when(channelService.requireByIdForMessaging(7L)).thenReturn(channel);
        when(markdown.render(eq("hello ws"), anySet())).thenReturn("<p>hello ws</p>");

        var durability = new Durability();
        var preAssigned = Message.preAssigned(500L, t, 7L, 42L, "hello ws", Instant.now());
        when(messageService.postBuffered(eq(channel), eq(user), eq("hello ws"), any()))
                .thenReturn(new MessageService.Posted(preAssigned, List.of(), durability));

        var handler = new ChatWsAppHandler(
                channelService, messageService, markdown, wsHub, rateLimiter,
                mentionService, channelAlerts, ChannelExtrasHook.NOOP, null);

        var session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("sess-1");
        var client = new WsClient(session, null, user, Instant.now());
        var body = JsonNode.createObjectNode(Map.of(
                "body", JsonNode.createStringNode("hello ws"),
                "clientId", JsonNode.createStringNode("cid-fail-1")));

        handler.handle(client, "/app/channels/7/send", body);
        durability.failed();

        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(wsHub).sendToUser(eq(42L), eq("/user/queue/notices"), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue())
                .containsEntry("level", "error")
                .containsEntry("clientId", "cid-fail-1")
                .containsEntry("body", "hello ws");
    }
}
