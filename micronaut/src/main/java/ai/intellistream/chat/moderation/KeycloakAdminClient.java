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

package ai.intellistream.chat.moderation;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.type.Argument;
import io.micronaut.json.JsonMapper;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Legacy single-tenant Keycloak Admin REST API write-through client (NOT wired into
 * {@link BanService} in multi-tenant Keycloak Organizations mode).
 *
 * <p><strong>Multi-tenant safety:</strong> Enabling realm-wide user disable in a shared Keycloak
 * realm would lock a user out of unrelated customer organizations when suspended in one tenant.
 * The Micronaut DI constructor therefore fails fast if
 * {@code ichat.moderation.keycloak-writethrough.enabled=true} is set.
 */
@Context
public class KeycloakAdminClient {

    private static final Logger log = LoggerFactory.getLogger(KeycloakAdminClient.class);
    private static final long RENEWAL_SKEW_NANOS = Duration.ofSeconds(30).toNanos();
    private static final Argument<Map<String, Object>> JSON_MAP = Argument.mapOf(String.class, Object.class);

    private final boolean configured;
    private final @Nullable String tokenUrl;
    private final @Nullable String usersUrl;
    private final @Nullable String clientBasicAuth;
    private final @Nullable HttpClient http;
    private final Duration timeout;
    private final JsonMapper jsonMapper;
    private final LongSupplier nanoTime;

    private final AtomicReference<@Nullable CachedToken> token = new AtomicReference<>();
    private final ReentrantLock refreshLock = new ReentrantLock();

    @Inject
    public KeycloakAdminClient(
            @Value("${ichat.moderation.keycloak-writethrough.enabled:false}") boolean enabled,
            @Value("${ichat.security.keycloak.issuer-uri:}") String issuerUri,
            @Value("${ichat.security.keycloak.client-id:}") String clientId,
            @Value("${micronaut.security.oauth2.clients.keycloak.client-secret:}") String clientSecret,
            @Value("${ichat.moderation.keycloak-writethrough.server-url:}") String serverUrlOverride,
            @Value("${ichat.moderation.keycloak-writethrough.timeout-millis:5000}") long timeoutMillis) {
        // Dedicated default JsonMapper without LongIdSerializer so numeric Long fields in
        // Keycloak's UserRepresentation (e.g. createdTimestamp) stay JSON numbers on PUT.
        this(failIfWriteThroughEnabled(enabled), issuerUri, clientId, clientSecret, serverUrlOverride, timeoutMillis,
                null,
                JsonMapper.createDefault(), System::nanoTime);
    }

    private static boolean failIfWriteThroughEnabled(boolean enabled) {
        if (enabled) {
            throw new IllegalStateException(
                    "ichat.moderation.keycloak-writethrough.enabled=true is unsupported in multi-tenant "
                            + "Keycloak Organizations mode: disabling a user realm-wide would lock them out "
                            + "of unrelated customer workspaces. Remove the user from their Keycloak "
                            + "organization or use per-workspace suspension in /admin instead.");
        }
        return false;
    }

    KeycloakAdminClient(boolean enabled, String issuerUri, String clientId, String clientSecret,
                        String serverUrlOverride, long timeoutMillis,
                        @Nullable HttpClient http, JsonMapper jsonMapper, LongSupplier nanoTime) {
        this.nanoTime = Objects.requireNonNull(nanoTime);
        this.jsonMapper = Objects.requireNonNull(jsonMapper);
        this.timeout = Duration.ofMillis(Math.max(250, timeoutMillis));
        this.configured = enabled;
        if (!enabled) {
            this.tokenUrl = null;
            this.usersUrl = null;
            this.clientBasicAuth = null;
            this.http = null;
            return;
        }
        var issuer = require(issuerUri, "the Keycloak issuer URI (KEYCLOAK_ISSUER_URI)");
        var id = require(clientId, "the OIDC client id (KEYCLOAK_CLIENT_ID)");
        var secret = require(clientSecret, "the OIDC client secret (KEYCLOAK_CLIENT_SECRET)");

        var marker = issuer.lastIndexOf("/realms/");
        if (marker < 0) {
            throw new IllegalStateException("ichat.moderation.keycloak-writethrough.enabled=true but the issuer URI '"
                    + issuer + "' is not a Keycloak realm URL (expected .../realms/<realm>)");
        }
        var realm = trimSlashes(issuer.substring(marker + "/realms/".length()));
        var base = blank(serverUrlOverride) ? trimSlashes(issuer.substring(0, marker))
                : trimSlashes(serverUrlOverride);

        this.tokenUrl = base + "/realms/" + realm + "/protocol/openid-connect/token";
        this.usersUrl = base + "/admin/realms/" + realm + "/users";
        this.clientBasicAuth = basicAuth(id, secret);
        this.http = Objects.requireNonNull(http, "an HttpClient is required when write-through is enabled");
    }

    @PreDestroy
    void close() {
        if (http != null) {
            http.close();
        }
    }

    public boolean isConfigured() {
        return configured;
    }

    public Result setEnabled(@Nullable String keycloakUserId, boolean enabled) {
        if (!configured) {
            return Result.NOT_CONFIGURED;
        }
        var userId = trimmed(keycloakUserId);
        var action = enabled ? "enable" : "disable";
        if (userId == null) {
            return failure(action, "<blank>", new IllegalArgumentException(
                    "the account has no Keycloak subject, so there is nothing to " + action));
        }
        String encodedId = encodePathSegment(userId);
        try {
            var user = withToken(bearer -> sendJsonGet(usersUrl + "/" + encodedId, bearer));
            if (user == null) {
                return failure(action, userId,
                        new IllegalStateException("Keycloak returned an empty user representation"));
            }
            var updated = new LinkedHashMap<String, Object>(user);
            updated.put("enabled", enabled);
            withToken(bearer -> {
                sendJsonPut(usersUrl + "/" + encodedId, bearer, updated);
                return null;
            });
            log.info("Keycloak account {} {}d", userId, action);
            return Result.applied("Keycloak account " + action + "d");
        } catch (RuntimeException e) {
            return failure(action, userId, e);
        }
    }

    public Result logoutAllSessions(@Nullable String keycloakUserId) {
        if (!configured) {
            return Result.NOT_CONFIGURED;
        }
        var userId = trimmed(keycloakUserId);
        if (userId == null) {
            return failure("log out", "<blank>", new IllegalArgumentException(
                    "the account has no Keycloak subject, so there are no sessions to end"));
        }
        String encodedId = encodePathSegment(userId);
        try {
            withToken(bearer -> {
                sendEmptyPost(usersUrl + "/" + encodedId + "/logout", bearer);
                return null;
            });
            log.info("Keycloak sessions terminated for {}", userId);
            return Result.applied("Keycloak sessions terminated");
        } catch (RuntimeException e) {
            return failure("log out", userId, e);
        }
    }

    public Result disableAndLogout(@Nullable String keycloakUserId) {
        var disabled = setEnabled(keycloakUserId, false);
        if (disabled.notConfigured()) {
            return disabled;
        }
        var loggedOut = logoutAllSessions(keycloakUserId);
        if (disabled.applied() && loggedOut.applied()) {
            return Result.applied("Keycloak account disabled and sessions terminated");
        }
        var detail = disabled.failed() && loggedOut.failed()
                ? disabled.detail() + "; " + loggedOut.detail()
                : (disabled.failed() ? disabled.detail() : loggedOut.detail());
        return Result.failed(detail);
    }

    private <T> T withToken(Function<String, T> call) {
        var bearer = accessToken();
        try {
            return call.apply("Bearer " + bearer);
        } catch (HttpStatusException e) {
            if (e.statusCode != 401) {
                throw e;
            }
            invalidate(bearer);
            return call.apply("Bearer " + accessToken());
        }
    }

    private String accessToken() {
        var cached = token.get();
        if (cached != null && cached.expiresAt() - nanoTime.getAsLong() > 0) {
            return cached.value();
        }
        refreshLock.lock();
        try {
            var current = token.get();
            if (current != null && current.expiresAt() - nanoTime.getAsLong() > 0) {
                return current.value();
            }
            var fresh = fetchToken();
            token.set(fresh);
            return fresh.value();
        } finally {
            refreshLock.unlock();
        }
    }

    private CachedToken fetchToken() {
        var req = HttpRequest.newBuilder(URI.create(Objects.requireNonNull(tokenUrl)))
                .timeout(timeout)
                .header("Authorization", Objects.requireNonNull(clientBasicAuth))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials", StandardCharsets.UTF_8))
                .build();
        var body = execute(req);
        Map<String, Object> response = parseJsonMap(body);
        if (response == null || !(response.get("access_token") instanceof String value) || value.isBlank()) {
            throw new IllegalStateException("Keycloak token response carried no access_token");
        }
        return new CachedToken(value, nanoTime.getAsLong() + renewAfterNanos(response.get("expires_in")));
    }

    private @Nullable Map<String, Object> sendJsonGet(String url, String bearer) {
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Authorization", bearer)
                .header("Accept", "application/json")
                .GET()
                .build();
        return parseJsonMap(execute(req));
    }

    private void sendJsonPut(String url, String bearer, Map<String, Object> payload) {
        byte[] json;
        try {
            json = jsonMapper.writeValueAsBytes(payload);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize user representation", e);
        }
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Authorization", bearer)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(json))
                .build();
        execute(req);
    }

    private void sendEmptyPost(String url, String bearer) {
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Authorization", bearer)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        execute(req);
    }

    private String execute(HttpRequest req) {
        try {
            var res = Objects.requireNonNull(http).send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new HttpStatusException(res.statusCode());
            }
            return res.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Keycloak HTTP request interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage() != null ? e.getMessage() : "I/O error", e);
        }
    }

    private @Nullable Map<String, Object> parseJsonMap(@Nullable String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return jsonMapper.readValue(body, JSON_MAP);
        } catch (IOException e) {
            throw new IllegalStateException("Invalid JSON from Keycloak: " + e.getMessage(), e);
        }
    }

    private static long renewAfterNanos(@Nullable Object expiresIn) {
        long seconds = switch (expiresIn) {
            case Number n -> n.longValue();
            case String s -> parseOr(s, 60);
            case null, default -> 60;
        };
        var lifetime = Duration.ofSeconds(Math.max(1, seconds)).toNanos();
        return Math.max(lifetime / 2, lifetime - RENEWAL_SKEW_NANOS);
    }

    private void invalidate(String stale) {
        var current = token.get();
        if (current != null && current.value().equals(stale)) {
            token.compareAndSet(current, null);
        }
    }

    private Result failure(String action, String userId, RuntimeException e) {
        var hint = remediation(e);
        var detail = "could not " + action + " Keycloak user " + userId + ": " + describe(e)
                + (hint == null ? "" : " — " + hint);
        log.error("KEYCLOAK WRITE-THROUGH FAILED — {}. The local suspension still applies; "
                + "the account remains usable in Keycloak until this is fixed.", detail, e);
        return Result.failed(detail);
    }

    private static @Nullable String remediation(RuntimeException e) {
        if (!(e instanceof HttpStatusException httpEx)) {
            return e instanceof IllegalArgumentException ? null
                    : "Keycloak could not be reached or answered unintelligibly — check the issuer URI, "
                    + "network reachability and ichat.moderation.keycloak-writethrough.server-url";
        }
        return switch (httpEx.statusCode) {
            case 400, 401 -> "the client-credentials grant was refused: enable 'Service accounts roles' "
                    + "on the OIDC client and check KEYCLOAK_CLIENT_SECRET";
            case 403 -> "the service account is missing the realm-management role 'manage-users' "
                    + "(view-users is not enough)";
            case 404 -> "Keycloak has no user with that id — the local account's subject may predate "
                    + "a realm rebuild";
            default -> null;
        };
    }

    private static String describe(RuntimeException e) {
        if (e instanceof HttpStatusException httpEx) {
            return "HTTP " + httpEx.statusCode;
        }
        var message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static String basicAuth(String clientId, String clientSecret) {
        var credentials = URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + ":" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        return "Basic " + Base64.getEncoder()
                .encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private static long parseOr(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String require(String value, String what) {
        if (blank(value)) {
            throw new IllegalStateException(
                    "ichat.moderation.keycloak-writethrough.enabled=true but " + what + " is not set");
        }
        return value.trim();
    }

    private static boolean blank(@Nullable String value) {
        return value == null || value.isBlank();
    }

    private static @Nullable String trimmed(@Nullable String value) {
        return blank(value) ? null : value.trim();
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String trimSlashes(String value) {
        return value.replaceAll("/+$", "");
    }

    private static final class HttpStatusException extends RuntimeException {
        final int statusCode;

        HttpStatusException(int statusCode) {
            super("HTTP " + statusCode);
            this.statusCode = statusCode;
        }
    }

    private record CachedToken(String value, long expiresAt) {}

    public enum Outcome {
        APPLIED,
        NOT_CONFIGURED,
        FAILED
    }

    public record Result(Outcome outcome, String detail) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(detail, "detail");
        }

        public static final Result NOT_CONFIGURED =
                new Result(Outcome.NOT_CONFIGURED, "Keycloak write-through is not enabled");

        public static Result applied(String detail) { return new Result(Outcome.APPLIED, detail); }
        public static Result failed(String detail) { return new Result(Outcome.FAILED, detail); }

        public boolean applied() { return outcome == Outcome.APPLIED; }
        public boolean notConfigured() { return outcome == Outcome.NOT_CONFIGURED; }
        public boolean failed() { return outcome == Outcome.FAILED; }
    }
}
