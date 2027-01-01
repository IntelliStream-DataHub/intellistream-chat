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

import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.service.ChannelAccessCache;
import ai.intellistream.chat.service.PresenceTracker;
import ai.intellistream.chat.web.dto.ChannelEvent;
import ai.intellistream.chat.web.dto.MessageDto;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.micronaut.context.annotation.Value;
import io.micronaut.json.JsonMapper;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Pushes lightweight channel unread, mention, thread-reply, and lifecycle alerts to each online
 * member's {@code /user/queue/channel-alerts} queue asynchronously off the send hot path.
 *
 * <p>Membership cache misses read from the primary DB via a write transaction so a lagging replica
 * can never re-cache a kicked/left user, and the JSON payload is encoded once before the fan-out
 * loop.
 */
@Singleton
public class ChannelAlertPublisher {

    private static final Logger log = LoggerFactory.getLogger(ChannelAlertPublisher.class);
    private static final String USER_QUEUE = "/user/queue/channel-alerts";
    private static final int PREVIEW_CHARS = 200;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final ChannelAccessCache accessCache;
    private final ChannelMemberRepository memberRepository;
    private final PresenceTracker presenceTracker;
    private final WsHub wsHub;
    private final JsonMapper jsonMapper;
    private final @Nullable SynchronousTransactionManager<Connection> txManager;
    private final Executor executor;
    private final @Nullable ExecutorService ownedExecutor;

    @Serdeable
    record ChannelMessageAlert(
            String type,
            Long channelId,
            Long id,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long parentId,
            String authorUsername,
            String authorDisplayName,
            String preview,
            List<String> mentions,
            List<String> threadParticipants) {}

    @Inject
    public ChannelAlertPublisher(ChannelAccessCache accessCache,
                                 ChannelMemberRepository memberRepository,
                                 PresenceTracker presenceTracker,
                                 WsHub wsHub,
                                 JsonMapper jsonMapper,
                                 SynchronousTransactionManager<Connection> txManager,
                                 @Value("${ichat.alerts.threads:4}") int threads,
                                 @Value("${ichat.alerts.queue-capacity:16384}") int queueCapacity) {
        this(accessCache, memberRepository, presenceTracker, wsHub, jsonMapper, txManager,
                createAlertExecutor(threads, queueCapacity),
                true);
    }

    private static ThreadPoolExecutor createAlertExecutor(int threads, int queueCapacity) {
        int n = Math.max(1, threads);
        var exec = new ThreadPoolExecutor(
                n, n, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(256, queueCapacity)),
                r -> {
                    var t = new Thread(r, "channel-alerts");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    ChannelAlertPublisher(ChannelAccessCache accessCache,
                          ChannelMemberRepository memberRepository,
                          PresenceTracker presenceTracker,
                          WsHub wsHub,
                          JsonMapper jsonMapper,
                          @Nullable SynchronousTransactionManager<Connection> txManager,
                          Executor executor,
                          boolean ownsExecutor) {
        this.accessCache = accessCache;
        this.memberRepository = memberRepository;
        this.presenceTracker = presenceTracker;
        this.wsHub = wsHub;
        this.jsonMapper = jsonMapper;
        this.txManager = txManager;
        this.executor = executor;
        this.ownedExecutor = ownsExecutor && executor instanceof ExecutorService es ? es : null;
    }

    public void alertMessage(MessageDto dto) {
        if (dto == null || dto.channelId() == null) return;
        if (presenceTracker.onlineUsernamesView().isEmpty()) return;
        try {
            executor.execute(() -> deliverMessage(dto));
        } catch (RejectedExecutionException ex) {
            log.warn("Channel alert queue saturated; dropping alert for message {}", dto.id());
        }
    }

    public void alertChannelEvent(Long channelId, ChannelEvent event) {
        alertChannelEvent(channelId, event, null);
    }

    public void alertChannelEvent(Long channelId, ChannelEvent event, @Nullable Set<String> preloadedMembers) {
        if (channelId == null || event == null) return;
        if (presenceTracker.onlineUsernamesView().isEmpty()) return;
        try {
            executor.execute(() -> deliverChannelEvent(channelId, event, preloadedMembers));
        } catch (RejectedExecutionException ex) {
            log.warn("Channel alert queue saturated; dropping {} for channel {}", event.type(), channelId);
        }
    }

    public Set<String> snapshotMembers(@Nullable Long channelId) {
        if (channelId == null) return Set.of();
        return loadMembersPrimary(channelId);
    }

    private Set<String> loadMembersPrimary(long channelId) {
        List<String> rows = txManager == null
                ? memberRepository.findMemberUsernamesByChannelId(channelId)
                : txManager.executeWrite(status -> memberRepository.findMemberUsernamesByChannelId(channelId));
        return rows == null || rows.isEmpty() ? Set.of() : Set.copyOf(new HashSet<>(rows));
    }

    private void deliverMessage(MessageDto dto) {
        try {
            var online = presenceTracker.onlineUsernamesView();
            if (online.isEmpty()) return;
            var members = accessCache.memberUsernames(dto.channelId(), this::loadMembersPrimary);
            if (members.isEmpty()) return;

            String author = dto.authorUsername();
            var smaller = members.size() <= online.size() ? members : online;
            var larger = members.size() <= online.size() ? online : members;
            var recipients = new ArrayList<String>(Math.min(smaller.size(), 32));
            for (String username : smaller) {
                if (!larger.contains(username) || username.equals(author)) continue;
                recipients.add(username);
            }
            if (recipients.isEmpty()) return;

            var alert = new ChannelMessageAlert(
                    "created",
                    dto.channelId(),
                    dto.id(),
                    dto.parentId(),
                    author,
                    dto.authorDisplayName() != null ? dto.authorDisplayName() : author,
                    preview(dto.bodyMarkdown()),
                    dto.mentions() != null ? dto.mentions() : List.of(),
                    dto.threadParticipants() != null ? dto.threadParticipants() : List.of());

            String rawJson = jsonMapper.writeValueAsString(alert);
            wsHub.sendRawJsonToUsernames(recipients, USER_QUEUE, rawJson);
        } catch (IOException | RuntimeException ex) {
            log.warn("Could not publish channel alerts for channel {}", dto.channelId(), ex);
        }
    }

    private void deliverChannelEvent(Long channelId, ChannelEvent event, @Nullable Set<String> preloadedMembers) {
        try {
            var online = presenceTracker.onlineUsernamesView();
            if (online.isEmpty()) return;
            var members = preloadedMembers != null
                    ? preloadedMembers
                    : accessCache.memberUsernames(channelId, this::loadMembersPrimary);
            if (members.isEmpty()) return;

            var smaller = members.size() <= online.size() ? members : online;
            var larger = members.size() <= online.size() ? online : members;
            var recipients = new ArrayList<String>(Math.min(smaller.size(), 32));
            for (String username : smaller) {
                if (larger.contains(username)) {
                    recipients.add(username);
                }
            }
            if (recipients.isEmpty()) return;

            String rawJson = jsonMapper.writeValueAsString(event);
            wsHub.sendRawJsonToUsernames(recipients, USER_QUEUE, rawJson);
        } catch (IOException | RuntimeException ex) {
            log.warn("Could not publish channel lifecycle alert for channel {}", channelId, ex);
        }
    }

    private static String preview(@Nullable String body) {
        if (body == null) return "";
        String flat = WHITESPACE.matcher(body).replaceAll(" ").trim();
        return flat.length() > PREVIEW_CHARS ? flat.substring(0, PREVIEW_CHARS - 1) + "…" : flat;
    }

    @PreDestroy
    void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }
}
