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

package ai.intellistream.chat.calls;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory state machine for live 1:1 ringing and active calls, keyed strictly by tenant-scoped
 * {@code userId} (and verified by {@code tenantId}) so identical handles across workspaces never
 * collide or block each other.
 */
@Singleton
public class CallRegistry {

    private final Map<String, Call> calls = new HashMap<>();
    private final Map<Long, String> engaged = new HashMap<>();
    private final ConcurrentHashMap<String, String> sessionToCall = new ConcurrentHashMap<>();
    private volatile int liveCallCount = 0;
    private final Clock clock;

    @Inject
    public CallRegistry() {
        this(Clock.systemUTC());
    }

    public CallRegistry(Clock clock) {
        this.clock = clock;
    }

    public boolean isSessionInCall(@Nullable String sessionId) {
        return sessionId != null && liveCallCount > 0 && sessionToCall.containsKey(sessionId);
    }

    public synchronized Call invite(long tenantId, Long conversationId,
                                    long callerUserId, String callerUsername,
                                    long calleeUserId, String calleeUsername,
                                    CallMedia media, @Nullable String callerSession) {
        if (callerUserId == calleeUserId) {
            throw new IllegalArgumentException("Cannot call yourself");
        }
        requireFree(callerUserId, callerUsername);
        requireFree(calleeUserId, calleeUsername);

        var call = Call.ringing(UUID.randomUUID().toString(), tenantId, conversationId,
                callerUserId, callerUsername, calleeUserId, calleeUsername,
                media, callerSession, clock.instant());
        calls.put(call.id(), call);
        liveCallCount = calls.size();
        engaged.put(callerUserId, call.id());
        engaged.put(calleeUserId, call.id());
        if (callerSession != null) {
            sessionToCall.put(callerSession, call.id());
        }
        return call;
    }

    public synchronized Optional<Call> accept(long tenantId, String callId,
                                              long calleeUserId, @Nullable String calleeSession) {
        var call = calls.get(callId);
        if (call == null || call.tenantId() != tenantId || call.state() != CallState.RINGING) {
            return Optional.empty();
        }
        if (call.calleeUserId() != calleeUserId) {
            return Optional.empty();
        }

        var answered = call.answered(calleeSession, clock.instant());
        calls.put(callId, answered);
        if (calleeSession != null) {
            sessionToCall.put(calleeSession, callId);
        }
        return Optional.of(answered);
    }

    public synchronized Optional<Call> end(long tenantId, String callId,
                                           @Nullable Long actorUserId, CallEndReason reason) {
        var call = calls.get(callId);
        if (call == null || call.tenantId() != tenantId) {
            return Optional.empty();
        }
        return endInternal(call, actorUserId, reason);
    }

    synchronized Optional<Call> end(String callId, @Nullable Long actorUserId, CallEndReason reason) {
        var call = calls.get(callId);
        if (call == null) {
            return Optional.empty();
        }
        return endInternal(call, actorUserId, reason);
    }

    private Optional<Call> endInternal(Call call, @Nullable Long actorUserId, CallEndReason reason) {
        if (actorUserId != null && !call.involvesUserId(actorUserId)) {
            return Optional.empty();
        }

        String callId = call.id();
        calls.remove(callId);
        liveCallCount = calls.size();
        release(call.callerUserId(), callId);
        release(call.calleeUserId(), callId);
        if (call.callerSession() != null) {
            sessionToCall.remove(call.callerSession(), callId);
        }
        if (call.calleeSession() != null) {
            sessionToCall.remove(call.calleeSession(), callId);
        }
        return Optional.of(call.ended(reason, clock.instant()));
    }

    public synchronized Optional<Call> find(long tenantId, String callId) {
        var call = calls.get(callId);
        return (call != null && call.tenantId() == tenantId) ? Optional.of(call) : Optional.empty();
    }

    synchronized Optional<Call> find(String callId) {
        return Optional.ofNullable(calls.get(callId));
    }

    public synchronized Optional<Call> current(long userId) {
        var id = engaged.get(userId);
        return id == null ? Optional.empty() : Optional.ofNullable(calls.get(id));
    }

    public List<Call> expireRinging(Duration timeout) {
        if (liveCallCount == 0) return List.of();
        synchronized (this) {
            if (calls.isEmpty()) return List.of();
            var cutoff = clock.instant().minus(timeout);
            var expired = new ArrayList<Call>();
            for (var call : List.copyOf(calls.values())) {
                if (call.state() == CallState.RINGING && call.ringingSince().isBefore(cutoff)) {
                    endInternal(call, null, CallEndReason.TIMEOUT).ifPresent(expired::add);
                }
            }
            return expired;
        }
    }

    public List<Call> endForSession(@Nullable String sessionId, CallEndReason reason) {
        if (sessionId == null || liveCallCount == 0) return List.of();
        var mappedCallId = sessionToCall.get(sessionId);
        if (mappedCallId == null) return List.of();
        synchronized (this) {
            var ended = new ArrayList<Call>(1);
            var call = calls.get(mappedCallId);
            if (call != null && call.usesSession(sessionId)) {
                endInternal(call, null, reason).ifPresent(ended::add);
            }
            return ended;
        }
    }

    public synchronized List<Call> endAllForUserId(long userId, CallEndReason reason) {
        var ended = new ArrayList<Call>(1);
        for (var call : List.copyOf(calls.values())) {
            if (call.involvesUserId(userId)) {
                endInternal(call, null, reason).ifPresent(ended::add);
            }
        }
        return ended;
    }

    public synchronized List<Call> live() {
        return List.copyOf(calls.values());
    }

    private void requireFree(long userId, String username) {
        var existing = engaged.get(userId);
        if (existing != null && calls.containsKey(existing)) {
            throw new CallBusyException(userId, username);
        }
        engaged.remove(userId);
    }

    private void release(long userId, String callId) {
        engaged.remove(userId, callId);
    }
}
