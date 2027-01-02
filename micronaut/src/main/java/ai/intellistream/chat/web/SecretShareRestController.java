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

import ai.intellistream.chat.domain.SecretShare;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.secretshare.ClientAddress;
import ai.intellistream.chat.secretshare.ClientSummary;
import ai.intellistream.chat.secretshare.SecretCodec;
import ai.intellistream.chat.secretshare.SecretShareService;
import ai.intellistream.chat.secretshare.SecretShareService.Outcome;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.web.dto.CreateSecretRequest;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import jakarta.validation.Valid;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * One-time secrets REST API. Creator endpoints require authentication; {@code status} and
 * {@code open} are anonymous + CSRF-exempt and authenticate via the link's 32-byte verifier.
 *
 * <p><strong>Netty {@code StreamingNettyByteBody} discard ordering:</strong> {@code status} and
 * {@code open} accept {@link ServerHttpRequest} and read the raw body manually so oversized payloads
 * are rejected before buffering. Micronaut's {@code StreamingNettyByteBody} retains off-heap Netty
 * buffers until either consumed via {@code toInputStream()} or explicitly released via
 * {@code allowDiscard()}; every early exit (rate-limit/auth failure before {@link #readVerifier},
 * or oversized {@code Content-Length}) must call {@code allowDiscard()} to avoid direct-memory
 * leaks and stalled HTTP/1.1 keep-alive connections.
 */
@Controller("/api/secrets")
@ExecuteOn(TaskExecutors.BLOCKING)
public class SecretShareRestController {

    private static final Pattern VERIFIER_BODY =
            Pattern.compile("\\s*\\{\\s*\"verifier\"\\s*:\\s*\"([A-Za-z0-9_-]{43})\"\\s*}\\s*");
    private static final int MAX_VERIFIER_BODY_BYTES = 256;
    private static final String ANONYMOUS_KEY = "(anonymous)";

    private final SecretShareService secrets;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;

    public SecretShareRestController(SecretShareService secrets,
                                     CurrentUser currentUser,
                                     RateLimiter rateLimiter) {
        this.secrets = secrets;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
    }

    @Post
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public HttpResponse<SecretShareService.Created> create(@Body @Valid CreateSecretRequest body,
                                                           Authentication auth,
                                                           TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        budget(me, "secret-create", 20);
        var created = secrets.create(me, body.payload(), body.verifier(), body.label(),
                Duration.ofSeconds(body.lifetimeSeconds()), body.audience(), Instant.now());
        return HttpResponse.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(created);
    }

    @Serdeable
    public record SecretPage(List<SecretShareService.SecretView> items, int page, boolean hasMore) {}

    @Get
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public HttpResponse<SecretPage> list(@QueryValue(defaultValue = "0") int page,
                                         Authentication auth,
                                         TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var result = secrets.list(me, page, Instant.now());
        return HttpResponse.ok(new SecretPage(result.items(), result.page(), result.hasMore()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Delete("/{publicId}")
    @Secured(SecurityRule.IS_AUTHENTICATED)
    public HttpResponse<SecretShareService.SecretView> revoke(@PathVariable String publicId,
                                                              Authentication auth,
                                                              TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        budget(me, "secret-revoke", 30);
        return HttpResponse.ok(secrets.revoke(me, publicId, Instant.now()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Post("/{publicId}/status")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @Consumes(MediaType.ALL)
    public HttpResponse<Map<String, Object>> status(@PathVariable String publicId,
                                                    ServerHttpRequest<?> request,
                                                    @Nullable Authentication auth,
                                                    @Nullable TenantContext tenant) {
        Optional<User> viewer;
        try {
            viewer = currentUser.signedIn(auth, tenant);
            if (viewer.isPresent()) {
                budget(viewer.get(), "secret-status", 60);
            } else {
                requireAnonymousBudget(request);
            }
        } catch (RuntimeException ex) {
            // Must release StreamingNettyByteBody before throwing; otherwise Netty holds the
            // unread request body buffer and stalls the keep-alive connection.
            request.byteBody().allowDiscard();
            throw ex;
        }
        var outcome = secrets.status(publicId, readVerifier(request), viewer.orElse(null), Instant.now());
        if (outcome instanceof Outcome.Ok<SecretShareService.Preview>(var preview)) {
            var body = new LinkedHashMap<String, Object>();
            body.put("creatorName", preview.creatorName());
            body.put("expiresAt", preview.expiresAt());
            body.put("audience", preview.audience());
            body.put("signedIn", viewer.isPresent());
            body.put("displaySeconds", preview.displaySeconds());
            return noStore(HttpStatus.OK, body);
        }
        return refusal(outcome);
    }

    @Post("/{publicId}/open")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @Consumes(MediaType.ALL)
    public HttpResponse<Map<String, Object>> open(@PathVariable String publicId,
                                                  ServerHttpRequest<?> request,
                                                  @Nullable Authentication auth,
                                                  @Nullable TenantContext tenant) {
        Optional<User> viewer;
        try {
            viewer = currentUser.signedIn(auth, tenant);
            if (viewer.isPresent()) {
                budget(viewer.get(), "secret-open", 30);
            } else {
                requireAnonymousBudget(request);
            }
        } catch (RuntimeException ex) {
            // Must release StreamingNettyByteBody before throwing (same Netty buffer contract as status()).
            request.byteBody().allowDiscard();
            throw ex;
        }
        String ip = ClientAddress.fromRequest(request);
        String client = ClientSummary.of(request.getHeaders().get(HttpHeaders.USER_AGENT));
        // Always include ip/client alongside viewer so cross-tenant opens of ANYONE secrets
        // (treated as external anonymous opens by SecretShareService) still record client metadata.
        var opener = new SecretShare.Opener(viewer.orElse(null), ip, client);
        var outcome = secrets.open(publicId, readVerifier(request), opener, Instant.now());
        if (outcome instanceof Outcome.Ok<SecretShareService.Opened>(var opened)) {
            var body = new LinkedHashMap<String, Object>();
            body.put("payload", SecretCodec.encode(opened.payload()));
            body.put("displaySeconds", opened.displaySeconds());
            return noStore(HttpStatus.OK, body);
        }
        return refusal(outcome);
    }

    private static HttpResponse<Map<String, Object>> refusal(Outcome<?> outcome) {
        return switch (outcome) {
            case Outcome.NotFound<?> n -> noStore(HttpStatus.NOT_FOUND, Map.of(
                    "code", "not_found",
                    "message", "This secret doesn't exist, or the key doesn't match it."));
            case Outcome.SignInRequired<?> s -> noStore(HttpStatus.UNAUTHORIZED, Map.of(
                    "code", "sign_in_required",
                    "message", "Sign in to open this secret."));
            case Outcome.Gone<?>(var state, var endedAt) -> {
                var body = new LinkedHashMap<String, Object>();
                body.put("code", "gone");
                body.put("state", state);
                body.put("endedAt", endedAt);
                yield noStore(HttpStatus.GONE, body);
            }
            case Outcome.Ok<?> ok -> throw new IllegalStateException("Not a refusal");
        };
    }

    private static HttpResponse<Map<String, Object>> noStore(HttpStatus status, Map<String, Object> body) {
        return HttpResponse.status(status)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(body);
    }

    /**
     * Reads at most {@value #MAX_VERIFIER_BODY_BYTES} bytes from the streaming request body and
     * extracts the 43-character base64url verifier. Declares {@code allowDiscard()} immediately
     * when {@code Content-Length} exceeds the cap so oversized bodies are drained/released without
     * allocating an input stream.
     */
    static @Nullable String readVerifier(ServerHttpRequest<?> request) {
        var byteBody = request.byteBody();
        long declared = byteBody.expectedLength().orElse(request.getContentLength());
        if (declared > MAX_VERIFIER_BODY_BYTES) {
            byteBody.allowDiscard();
            return null;
        }
        byte[] body;
        try (var in = byteBody.toInputStream()) {
            body = in.readNBytes(MAX_VERIFIER_BODY_BYTES + 1);
        } catch (IOException e) {
            return null;
        }
        if (body.length > MAX_VERIFIER_BODY_BYTES) {
            return null;
        }
        var m = VERIFIER_BODY.matcher(new String(body, StandardCharsets.UTF_8));
        return m.matches() ? m.group(1) : null;
    }

    private void budget(User user, String action, int perMinute) {
        if (!rateLimiter.tryAcquire(user, action, perMinute, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException(action + " rate exceeded");
        }
    }

    private void budget(String key, String action, int perMinute) {
        if (!rateLimiter.tryAcquire(key, action, perMinute, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException(action + " rate exceeded");
        }
    }

    private void requireAnonymousBudget(ServerHttpRequest<?> request) {
        if (rateLimiter.isOverLimit(ANONYMOUS_KEY, "secret-anonymous", 300, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("secret-anonymous rate exceeded");
        }
        var address = ClientAddress.fromRequest(request);
        budget(address == null ? "(unknown address)" : address, "secret-anonymous-address", 30);
        budget(ANONYMOUS_KEY, "secret-anonymous", 300);
    }
}
