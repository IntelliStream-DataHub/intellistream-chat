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
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Delivers lightweight channel unread/mention/lifecycle alerts to each online member's single
 * {@code /user/queue/channel-alerts} queue, mirroring {@link ConversationAlertPublisher}.
 *
 * <p>This eliminates the {@code O(joined_channels)} per-tab STOMP SUBSCRIBE fan-out on every page
 * navigation: each browser tab subscribes only to its active channel topic plus this single user
 * queue.
 *
 * <p>Dispatched asynchronously off the message send thread so hot-path send latency is untouched,
 * and intersects the cached member list with {@link PresenceTracker#onlineUsernamesView()} so work
 * scales with online recipients rather than total offline membership.
 */
@Component
public class ChannelAlertPublisher {

    private static final Logger log = LoggerFactory.getLogger(ChannelAlertPublisher.class);
    private static final int PREVIEW_CHARS = 200;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final org.springframework.messaging.MessageHeaders JSON_MESSAGE_HEADERS =
            new org.springframework.messaging.MessageHeaders(Map.of(
                    org.springframework.messaging.MessageHeaders.CONTENT_TYPE,
                    org.springframework.util.MimeTypeUtils.APPLICATION_JSON));

    private final ChannelAccessCache accessCache;
    private final ChannelMemberRepository memberRepository;
    private final PresenceTracker presenceTracker;
    private final SimpMessagingTemplate broker;
    private final tools.jackson.databind.ObjectMapper objectMapper;
    private final java.util.concurrent.Executor executor;
    private final ExecutorService ownedExecutor;
    private final org.springframework.transaction.support.TransactionTemplate primaryTx;

    @org.springframework.beans.factory.annotation.Autowired
    public ChannelAlertPublisher(ChannelAccessCache accessCache,
                                 ChannelMemberRepository memberRepository,
                                 PresenceTracker presenceTracker,
                                 SimpMessagingTemplate broker,
                                 org.springframework.beans.factory.ObjectProvider<tools.jackson.databind.ObjectMapper> objectMapperProvider,
                                 org.springframework.beans.factory.ObjectProvider<org.springframework.transaction.PlatformTransactionManager> txManagerProvider,
                                 @org.springframework.beans.factory.annotation.Value("${ichat.alerts.threads:4}") int threads,
                                 @org.springframework.beans.factory.annotation.Value("${ichat.alerts.queue-capacity:16384}") int queueCapacity) {
        this(accessCache, memberRepository, presenceTracker, broker,
                objectMapperProvider == null ? null : objectMapperProvider.getIfAvailable(),
                txManagerProvider == null ? null : txManagerProvider.getIfAvailable(),
                new ThreadPoolExecutor(
                        Math.max(1, threads), Math.max(1, threads), 60L, TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(Math.max(256, queueCapacity)),
                        r -> {
                            var t = new Thread(r, "channel-alerts");
                            t.setDaemon(true);
                            return t;
                        },
                        new ThreadPoolExecutor.AbortPolicy()),
                true);
    }

    /** Test constructor allowing a synchronous executor and optional transaction manager. */
    ChannelAlertPublisher(ChannelAccessCache accessCache,
                          ChannelMemberRepository memberRepository,
                          PresenceTracker presenceTracker,
                          SimpMessagingTemplate broker,
                          org.springframework.transaction.PlatformTransactionManager txManager,
                          java.util.concurrent.Executor executor) {
        this(accessCache, memberRepository, presenceTracker, broker, null, txManager, executor, false);
    }

    /** Test constructor allowing pre-serialization verification with a supplied ObjectMapper. */
    ChannelAlertPublisher(ChannelAccessCache accessCache,
                          ChannelMemberRepository memberRepository,
                          PresenceTracker presenceTracker,
                          SimpMessagingTemplate broker,
                          tools.jackson.databind.ObjectMapper objectMapper,
                          org.springframework.transaction.PlatformTransactionManager txManager,
                          java.util.concurrent.Executor executor) {
        this(accessCache, memberRepository, presenceTracker, broker, objectMapper, txManager, executor, false);
    }

    private ChannelAlertPublisher(ChannelAccessCache accessCache,
                                  ChannelMemberRepository memberRepository,
                                  PresenceTracker presenceTracker,
                                  SimpMessagingTemplate broker,
                                  tools.jackson.databind.ObjectMapper objectMapper,
                                  org.springframework.transaction.PlatformTransactionManager txManager,
                                  java.util.concurrent.Executor executor,
                                  boolean ownsExecutor) {
        this.accessCache = accessCache;
        this.memberRepository = memberRepository;
        this.presenceTracker = presenceTracker;
        this.broker = broker;
        this.objectMapper = objectMapper;
        this.executor = executor;
        this.ownedExecutor = ownsExecutor && executor instanceof ExecutorService es ? es : null;
        // Non-readOnly TransactionTemplate forces membership cache fills onto the primary DB so a
        // lagging read replica can never re-cache a kicked/left member into private channel alerts.
        this.primaryTx = txManager == null
                ? null : new org.springframework.transaction.support.TransactionTemplate(txManager);
    }

    private Set<String> loadMembersPrimary(Long channelId) {
        java.util.List<String> rows = primaryTx == null
                ? memberRepository.findUsernamesByChannelId(channelId)
                : primaryTx.execute(status -> memberRepository.findUsernamesByChannelId(channelId));
        return rows == null || rows.isEmpty() ? Set.of() : Set.copyOf(new HashSet<>(rows));
    }

    /** Push a lightweight unread/mention alert for a newly committed channel message. */
    public void alertMessage(MessageDto dto) {
        if (dto == null || dto.channelId() == null) return;
        if (presenceTracker.onlineUsernamesView().isEmpty()) return;
        try {
            executor.execute(() -> deliverMessage(dto));
        } catch (RejectedExecutionException ex) {
            log.warn("Channel alert queue saturated; dropping alert for message {}", dto.id());
        }
    }

    /** Push a channel lifecycle event (rename/archive/unarchive/delete) to online members. */
    public void alertChannelEvent(Long channelId, ChannelEvent event) {
        alertChannelEvent(channelId, event, null);
    }

    /** Variant accepting pre-captured member usernames (used by channel destruction after delete). */
    public void alertChannelEvent(Long channelId, ChannelEvent event, Set<String> preloadedMembers) {
        if (channelId == null || event == null) return;
        if (presenceTracker.onlineUsernamesView().isEmpty()) return;
        try {
            executor.execute(() -> deliverChannelEvent(channelId, event, preloadedMembers));
        } catch (RejectedExecutionException ex) {
            log.warn("Channel alert queue saturated; dropping {} for channel {}", event.type(), channelId);
        }
    }

    /** Capture current member usernames from the primary before a channel is destroyed. */
    public Set<String> snapshotMembers(Long channelId) {
        if (channelId == null) return Set.of();
        return loadMembersPrimary(channelId);
    }

    private void deliverMessage(MessageDto dto) {
        try {
            var online = presenceTracker.onlineUsernamesView();
            if (online.isEmpty()) return;
            var members = accessCache.memberUsernames(dto.channelId(), this::loadMembersPrimary);
            if (members.isEmpty()) return;

            var payload = new HashMap<String, Object>(10);
            payload.put("type", "created");
            payload.put("channelId", dto.channelId());
            payload.put("id", dto.id());
            if (dto.parentId() != null) payload.put("parentId", dto.parentId());
            payload.put("authorUsername", dto.authorUsername());
            payload.put("authorDisplayName", dto.authorDisplayName() != null ? dto.authorDisplayName() : dto.authorUsername());
            payload.put("preview", preview(dto.bodyMarkdown()));
            payload.put("mentions", dto.mentions() != null ? dto.mentions() : List.of());
            payload.put("threadParticipants", dto.threadParticipants() != null ? dto.threadParticipants() : List.of());

            // Serialize once before the fan-out loop so an N-member room pays one Jackson encode
            // instead of N identical serializations.
            byte[] preEncoded = encodeOnce(payload);
            var author = dto.authorUsername();
            var smaller = members.size() <= online.size() ? members : online;
            var larger = members.size() <= online.size() ? online : members;
            for (var username : smaller) {
                if (!larger.contains(username)) continue;
                if (username.equals(author)) continue;
                sendAlert(username, payload, preEncoded);
            }
        } catch (RuntimeException ex) {
            log.warn("Could not publish channel alerts for channel {}", dto.channelId(), ex);
        }
    }

    private void deliverChannelEvent(Long channelId, ChannelEvent event, Set<String> preloadedMembers) {
        try {
            var online = presenceTracker.onlineUsernamesView();
            if (online.isEmpty()) return;
            var members = preloadedMembers != null
                    ? preloadedMembers
                    : accessCache.memberUsernames(channelId, this::loadMembersPrimary);
            if (members.isEmpty()) return;

            byte[] preEncoded = encodeOnce(event);
            var smaller = members.size() <= online.size() ? members : online;
            var larger = members.size() <= online.size() ? online : members;
            for (var username : smaller) {
                if (!larger.contains(username)) continue;
                sendAlert(username, event, preEncoded);
            }
        } catch (RuntimeException ex) {
            log.warn("Could not publish channel lifecycle alert for channel {}", channelId, ex);
        }
    }

    private byte[] encodeOnce(Object payload) {
        if (objectMapper == null) return null;
        try {
            return objectMapper.writeValueAsBytes(payload);
        } catch (RuntimeException ex) {
            log.debug("Falling back to template conversion for channel alert: {}", ex.toString());
            return null;
        }
    }

    private void sendAlert(String username, Object fallbackPayload, byte[] preEncoded) {
        if (preEncoded != null) {
            // Bypass SimpMessagingTemplate's CompositeMessageConverter: passing byte[] with
            // application/json to convertAndSendToUser skips ByteArrayMessageConverter
            // (application/octet-stream) and hits JacksonJsonMessageConverter, which Base64-encodes
            // the bytes into a JSON string. Sending a pre-built Message<byte[]> delivers raw UTF-8
            // JSON directly to UserDestinationMessageHandler with zero per-recipient encoding.
            var prefix = broker.getUserDestinationPrefix();
            if (prefix == null) prefix = "/user/";
            var safeUser = org.springframework.util.StringUtils.replace(username, "/", "%2F");
            var msg = org.springframework.messaging.support.MessageBuilder.createMessage(
                    preEncoded, JSON_MESSAGE_HEADERS);
            broker.send(prefix + safeUser + "/queue/channel-alerts", msg);
        } else {
            broker.convertAndSendToUser(username, "/queue/channel-alerts", fallbackPayload);
        }
    }

    private static String preview(String body) {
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
