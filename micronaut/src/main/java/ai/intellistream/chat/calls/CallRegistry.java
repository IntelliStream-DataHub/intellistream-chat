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

/** In-memory state machine for live 1:1 ringing and active calls. */
@Singleton
public class CallRegistry {

    private final Map<String, Call> calls = new HashMap<>();
    private final Map<String, String> engaged = new HashMap<>();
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

    public synchronized Call invite(Long conversationId, String caller, String callee,
                                    CallMedia media, @Nullable String callerSession) {
        if (caller.equals(callee)) {
            throw new IllegalArgumentException("Cannot call yourself");
        }
        requireFree(caller);
        requireFree(callee);

        var call = Call.ringing(UUID.randomUUID().toString(), conversationId, caller, callee,
                media, callerSession, clock.instant());
        calls.put(call.id(), call);
        liveCallCount = calls.size();
        engaged.put(caller, call.id());
        engaged.put(callee, call.id());
        if (callerSession != null) {
            sessionToCall.put(callerSession, call.id());
        }
        return call;
    }

    public synchronized Optional<Call> accept(String callId, String callee, @Nullable String calleeSession) {
        var call = calls.get(callId);
        if (call == null || call.state() != CallState.RINGING) return Optional.empty();
        if (!call.callee().equals(callee)) return Optional.empty();

        var answered = call.answered(calleeSession, clock.instant());
        calls.put(callId, answered);
        if (calleeSession != null) {
            sessionToCall.put(calleeSession, callId);
        }
        return Optional.of(answered);
    }

    public synchronized Optional<Call> end(String callId, @Nullable String actor, CallEndReason reason) {
        var call = calls.get(callId);
        if (call == null) return Optional.empty();
        if (actor != null && !call.involves(actor)) return Optional.empty();

        calls.remove(callId);
        liveCallCount = calls.size();
        release(call.caller(), callId);
        release(call.callee(), callId);
        if (call.callerSession() != null) {
            sessionToCall.remove(call.callerSession(), callId);
        }
        if (call.calleeSession() != null) {
            sessionToCall.remove(call.calleeSession(), callId);
        }
        return Optional.of(call.ended(reason, clock.instant()));
    }

    public synchronized Optional<Call> find(String callId) {
        return Optional.ofNullable(calls.get(callId));
    }

    public synchronized Optional<Call> current(String username) {
        var id = engaged.get(username);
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
                    end(call.id(), null, CallEndReason.TIMEOUT).ifPresent(expired::add);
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
                end(call.id(), null, reason).ifPresent(ended::add);
            }
            return ended;
        }
    }

    public synchronized List<Call> endAllFor(String username, CallEndReason reason) {
        var ended = new ArrayList<Call>(1);
        for (var call : List.copyOf(calls.values())) {
            if (call.involves(username)) {
                end(call.id(), null, reason).ifPresent(ended::add);
            }
        }
        return ended;
    }

    public synchronized List<Call> live() {
        return List.copyOf(calls.values());
    }

    private void requireFree(String username) {
        var existing = engaged.get(username);
        if (existing != null && calls.containsKey(existing)) {
            throw new CallBusyException(username);
        }
        engaged.remove(username);
    }

    private void release(String username, String callId) {
        engaged.remove(username, callId);
    }
}
