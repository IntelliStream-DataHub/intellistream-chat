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

package ai.intellistream.chat.security;

import ai.intellistream.chat.config.SecurityHeadersFilter;
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.service.ApiKeyService;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.async.publisher.Publishers;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.filters.AuthenticationFetcher;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;

import java.net.InetAddress;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Authenticates requests carrying {@code Authorization: Bearer ichat_...} personal API keys.
 *
 * <p>Security invariants (matching Spring's {@code ApiKeyAuthenticationFilter}):
 * <ul>
 *   <li>Resolves the real client IP through trusted reverse-proxy {@code X-Forwarded-For} hops so
 *       deployments behind loopback/private nginx never share one global lockout bucket.</li>
 *   <li>Uses two-tier invalid-key budgets — per-{@code (clientIp + keyPrefix)} (30/min) and
 *       per-{@code clientIp} across distinct well-formed prefixes (120/min) — so a single looping
 *       expired key cannot lock out other valid keys behind the same NAT/office IP.</li>
 *   <li>Rejects structurally malformed tokens before touching Postgres.</li>
 *   <li>Returns {@link ApiKeyAuthentication} carrying {@code ROLE_USER} only — never {@code ROLE_ADMIN}.</li>
 * </ul>
 */
@Singleton
public class ApiKeyAuthenticationFetcher implements AuthenticationFetcher<HttpRequest<?>> {

    public static final int MAX_INVALID_PER_PREFIX_PER_MIN = 30;
    public static final int MAX_INVALID_PER_IP_PER_MIN = 120;
    public static final Duration INVALID_KEY_WINDOW = Duration.ofMinutes(1);
    private static final String INVALID_PREFIX_ACTION = "api-key-invalid-prefix";
    private static final String INVALID_IP_ACTION = "api-key-invalid-ip";
    private static final int PREFIX_BUCKET_LEN = 12;
    private static final int MAX_IP_LITERAL_LEN = 45;

    private final ApiKeyService apiKeyService;
    private final RateLimiter rateLimiter;
    private final ExecutorService blockingExecutor;
    private final Semaphore verifyPermits;
    private final long verifyAcquireTimeoutMs;

    public ApiKeyAuthenticationFetcher(ApiKeyService apiKeyService,
                                       RateLimiter rateLimiter,
                                       @Named(TaskExecutors.BLOCKING) ExecutorService blockingExecutor,
                                       @Value("${ichat.api-keys.max-concurrent-verifications:8}") int maxConcurrentVerifications,
                                       @Value("${ichat.api-keys.verify-acquire-timeout-ms:2000}") long verifyAcquireTimeoutMs) {
        this.apiKeyService = apiKeyService;
        this.rateLimiter = rateLimiter;
        this.blockingExecutor = blockingExecutor;
        this.verifyPermits = new Semaphore(Math.max(1, maxConcurrentVerifications));
        this.verifyAcquireTimeoutMs = Math.max(1L, verifyAcquireTimeoutMs);
    }

    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public Publisher<Authentication> fetchAuthentication(HttpRequest<?> request) {
        String rawToken = extractApiKeyBearer(request);
        if (rawToken == null) {
            return Publishers.empty();
        }
        String clientIp = resolveClientIp(request);
        boolean wellFormed = ApiKeyService.looksLikeApiKey(rawToken);
        boolean dbEligible = apiKeyService.isEnabled() && wellFormed;
        String prefixKey = clientIp + ":" + (dbEligible
                ? rawToken.substring(0, Math.min(PREFIX_BUCKET_LEN, rawToken.length()))
                : (wellFormed ? "disabled" : "malformed"));

        // Check per-(IP + prefix) first so one broken key hits 429 on its own prefix without
        // blocking other valid keys behind the same NAT IP.
        if (rateLimiter.isOverLimit(prefixKey, INVALID_PREFIX_ACTION, MAX_INVALID_PER_PREFIX_PER_MIN, INVALID_KEY_WINDOW)
                || (dbEligible && rateLimiter.isOverLimit(clientIp, INVALID_IP_ACTION, MAX_INVALID_PER_IP_PER_MIN, INVALID_KEY_WINDOW))) {
            return errorPublisher(new RateLimitExceededException("Too many invalid API key attempts"));
        }

        // Fast-reject malformed/disabled keys on the event loop without ever touching Postgres.
        if (!dbEligible) {
            if (!rateLimiter.tryAcquire(prefixKey, INVALID_PREFIX_ACTION, MAX_INVALID_PER_PREFIX_PER_MIN, INVALID_KEY_WINDOW)) {
                return errorPublisher(new RateLimitExceededException("Too many invalid API key attempts"));
            }
            return Publishers.empty();
        }

        // Offload DB lookup onto virtual-thread blocking executor using a Reactive-Streams-compliant
        // single-shot Publisher (never emits null, suppresses signals after cancel, and bounds
        // concurrent DB verifications via a timed virtual-thread Semaphore so bursts queue smoothly
        // while sustained floods shed load before starving Hikari).
        return subscriber -> {
            AtomicBoolean requested = new AtomicBoolean(false);
            AtomicBoolean cancelled = new AtomicBoolean(false);
            subscriber.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                    if (n <= 0 || !requested.compareAndSet(false, true) || cancelled.get()) {
                        return;
                    }
                    try {
                        blockingExecutor.execute(() -> {
                            if (cancelled.get()) {
                                return;
                            }
                            boolean acquired = false;
                            try {
                                acquired = verifyPermits.tryAcquire(verifyAcquireTimeoutMs, TimeUnit.MILLISECONDS);
                                if (!acquired) {
                                    if (!cancelled.get()) {
                                        subscriber.onError(new RateLimitExceededException(
                                                "Too many concurrent API key verification attempts"));
                                    }
                                    return;
                                }
                                if (cancelled.get()) {
                                    return;
                                }
                                var result = apiKeyService.verify(rawToken);
                                if (cancelled.get()) {
                                    return;
                                }
                                if (result instanceof ApiKeyService.VerifyResult.Valid valid) {
                                    var owner = valid.owner();
                                    var tenant = valid.tenant();
                                    subscriber.onNext(new ApiKeyAuthentication(
                                            tenant.id(), tenant.slug(), owner.id(), owner.username(), owner.subject()));
                                    if (!cancelled.get()) {
                                        subscriber.onComplete();
                                    }
                                } else if (result instanceof ApiKeyService.VerifyResult.Suspended suspended) {
                                    subscriber.onError(new AccountSuspendedException(suspended.owner().username()));
                                } else {
                                    boolean blocked = !rateLimiter.tryAcquire(
                                            prefixKey, INVALID_PREFIX_ACTION, MAX_INVALID_PER_PREFIX_PER_MIN, INVALID_KEY_WINDOW)
                                            || !rateLimiter.tryAcquire(
                                            clientIp, INVALID_IP_ACTION, MAX_INVALID_PER_IP_PER_MIN, INVALID_KEY_WINDOW);
                                    if (!cancelled.get()) {
                                        if (blocked) {
                                            subscriber.onError(new RateLimitExceededException("Too many invalid API key attempts"));
                                        } else {
                                            subscriber.onComplete();
                                        }
                                    }
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                if (!cancelled.get()) {
                                    subscriber.onError(ie);
                                }
                            } catch (Throwable t) {
                                if (!cancelled.get()) {
                                    subscriber.onError(t);
                                }
                            } finally {
                                if (acquired) {
                                    verifyPermits.release();
                                }
                            }
                        });
                    } catch (Throwable rejected) {
                        if (!cancelled.get()) {
                            subscriber.onError(rejected);
                        }
                    }
                }

                @Override
                public void cancel() {
                    cancelled.set(true);
                    requested.set(true);
                }
            });
        };
    }

    private static Publisher<Authentication> errorPublisher(Throwable error) {
        return subscriber -> {
            AtomicBoolean sent = new AtomicBoolean(false);
            subscriber.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                    if (n > 0 && sent.compareAndSet(false, true)) {
                        subscriber.onError(error);
                    }
                }

                @Override
                public void cancel() {
                    sent.set(true);
                }
            });
        };
    }

    public static String extractApiKeyBearer(HttpRequest<?> request) {
        String authHeader = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || authHeader.length() < 8) {
            return null;
        }
        if (!authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = authHeader.substring(7).trim();
        return token.startsWith(ApiKeyService.TOKEN_PREFIX) ? token : null;
    }

    /**
     * Resolves the client IP using {@code X-Forwarded-For} (rightmost non-trusted hop) ONLY when
     * the immediate socket peer is a trusted internal reverse proxy. Public peers cannot spoof it.
     */
    static String resolveClientIp(HttpRequest<?> request) {
        var remote = request.getRemoteAddress();
        String fallback = (remote != null && remote.getAddress() != null)
                ? remote.getAddress().getHostAddress() : "unknown";
        if (!SecurityHeadersFilter.isTrustedProxyAddress(remote)) {
            return fallback;
        }
        String xff = request.getHeaders().get("X-Forwarded-For");
        if (xff == null || xff.isBlank()) {
            return fallback;
        }
        String[] parts = xff.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i].trim();
            if (candidate.isEmpty()) continue;
            InetAddress addr = parseIpLiteral(candidate);
            if (addr == null) {
                return fallback;
            }
            if (!SecurityHeadersFilter.isTrustedProxy(addr)) {
                return addr.getHostAddress();
            }
        }
        return fallback;
    }

    /**
     * Parses strictly numeric IPv4/IPv6 literals via {@link InetAddress#ofLiteral(String)} so
     * attacker-supplied hostnames in {@code X-Forwarded-For} can never trigger blocking DNS
     * lookups on the Netty event loop.
     */
    static @Nullable InetAddress parseIpLiteral(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.strip();
        if (s.length() > 2 && s.charAt(0) == '[' && s.charAt(s.length() - 1) == ']') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.isEmpty() || s.length() > MAX_IP_LITERAL_LEN || s.indexOf('%') >= 0) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(s);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
