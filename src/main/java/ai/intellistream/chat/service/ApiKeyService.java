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

import ai.intellistream.chat.domain.ApiKey;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ApiKeyRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Lifecycle and verification of user personal API keys ({@code ichat_...}).
 *
 * <p>Keys carry 256 bits of CSPRNG entropy, expire strictly after 1, 7, or 30 days, and are stored
 * exclusively as SHA-256 hex digests. Authentication runs in a primary-DB transaction (never
 * read-only replica) so freshly created keys work immediately and revoked keys stop working
 * immediately.
 */
@Service
public class ApiKeyService {

    public static final String TOKEN_PREFIX = "ichat_";
    public static final Set<Integer> ALLOWED_EXPIRY_DAYS = Set.of(1, 7, 30);
    private static final int RANDOM_BYTES = 32;
    private static final int DISPLAY_PREFIX_LEN = 12;
    private static final int MAX_NAME_LEN = 100;
    private static final Duration LAST_USED_THROTTLE = Duration.ofMinutes(5);

    private static final SecureRandom RNG = new SecureRandom();

    private final ApiKeyRepository keys;
    private final UserRepository users;
    private final boolean enabled;
    private final int maxActivePerUser;

    public ApiKeyService(ApiKeyRepository keys,
                         UserRepository users,
                         @Value("${ichat.api-keys.enabled:true}") boolean enabled,
                         @Value("${ichat.api-keys.max-active-per-user:10}") int maxActivePerUser) {
        this.keys = keys;
        this.users = users;
        this.enabled = enabled;
        this.maxActivePerUser = Math.max(1, maxActivePerUser);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public record CreatedKey(ApiKey apiKey, String plaintextToken) {}

    public record AuthenticatedKey(Long keyId, User user) {}

    /**
     * Structured outcome of verifying an API key so callers (notably {@code ApiKeyAuthenticationFilter})
     * can distinguish an active key belonging to a suspended account (403 {@code account_suspended})
     * from a missing, revoked, or expired key (401 {@code invalid_token}).
     */
    public sealed interface VerifyResult permits VerifyResult.Valid, VerifyResult.Suspended, VerifyResult.Invalid {
        record Valid(AuthenticatedKey key) implements VerifyResult {}
        record Suspended(User user) implements VerifyResult {}
        record Invalid() implements VerifyResult {}
        Invalid INVALID = new Invalid();
    }

    /** True when {@code rawToken} has the syntactic shape of an IntelliStream Chat personal API key. */
    public static boolean looksLikeApiKey(String rawToken) {
        if (rawToken == null || !rawToken.startsWith(TOKEN_PREFIX)) {
            return false;
        }
        int len = rawToken.length();
        // TOKEN_PREFIX (6) + 43 base64url chars = 49; reject grossly short or oversized values.
        if (len < 20 || len > 128) {
            return false;
        }
        for (int i = TOKEN_PREFIX.length(); i < len; i++) {
            char c = rawToken.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** Create a new personal API key for {@code owner}. The plaintext token is returned once. */
    @Transactional
    public CreatedKey create(User owner, String rawName, int expiryDays) {
        if (!enabled) {
            throw new PublicBadRequestException("Personal API keys are disabled on this server.");
        }
        if (!ALLOWED_EXPIRY_DAYS.contains(expiryDays)) {
            throw new PublicBadRequestException("Expiry must be 1, 7, or 30 days.");
        }
        var name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw new PublicBadRequestException("API key name is required.");
        }
        if (name.length() > MAX_NAME_LEN) {
            throw new PublicBadRequestException("API key name must be at most " + MAX_NAME_LEN + " characters.");
        }

        // Lock the owner's user row so concurrent creates serialise the active-key count and insert.
        var managedOwner = users.findByIdForUpdate(owner.getId())
                .orElseThrow(() -> new IllegalStateException("User missing: " + owner.getId()));
        var now = Instant.now();
        long active = keys.countActiveByUserId(managedOwner.getId(), now);
        if (active >= maxActivePerUser) {
            throw new PublicBadRequestException(
                    "You can have at most " + maxActivePerUser + " active API keys. Revoke an unused key first.");
        }

        byte[] bytes = new byte[RANDOM_BYTES];
        RNG.nextBytes(bytes);
        String token = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String prefix = token.substring(0, Math.min(DISPLAY_PREFIX_LEN, token.length()));
        String hash = sha256Hex(token);
        var expiresAt = now.plus(Duration.ofDays(expiryDays));

        var saved = keys.save(new ApiKey(managedOwner, name, prefix, hash, now, expiresAt));
        return new CreatedKey(saved, token);
    }

    /**
     * List a user's API keys (newest first). Runs on the primary DB so a newly created or revoked
     * key is immediately reflected when `/profile` reloads.
     */
    @Transactional
    public List<ApiKey> listForUser(User owner) {
        return keys.findAllByUserIdOrderByCreatedAtDesc(owner.getId());
    }

    /** Revoke a key owned by {@code owner}. Returns 404 if missing or owned by someone else. */
    @Transactional
    public ApiKey revoke(User owner, Long keyId) {
        var key = keys.findByIdAndUserId(keyId, owner.getId())
                .orElseThrow(() -> new ResourceNotFoundException("API key not found."));
        key.revoke(Instant.now());
        return key;
    }

    /**
     * Verify a raw {@code ichat_...} bearer token against the primary DB.
     *
     * <p>Returns empty for unknown, revoked, expired, or disabled keys, or when the owning user is
     * suspended. Updates {@code last_used_at} at most once every 5 minutes per key.
     */
    @Transactional
    public Optional<AuthenticatedKey> authenticate(String rawToken) {
        return verify(rawToken) instanceof VerifyResult.Valid valid
                ? Optional.of(valid.key())
                : Optional.empty();
    }

    /**
     * Same verification as {@link #authenticate(String)}, preserving the distinction between a
     * suspended owner ({@link VerifyResult.Suspended}) and an invalid/expired/revoked key
     * ({@link VerifyResult.Invalid}).
     */
    @Transactional
    public VerifyResult verify(String rawToken) {
        if (!enabled || !looksLikeApiKey(rawToken)) {
            return VerifyResult.INVALID;
        }
        var now = Instant.now();
        var opt = keys.findByKeyHashWithUser(sha256Hex(rawToken));
        if (opt.isEmpty()) {
            return VerifyResult.INVALID;
        }
        var key = opt.get();
        if (!key.isActive(now)) {
            return VerifyResult.INVALID;
        }
        var user = key.getUser();
        if (user == null) {
            return VerifyResult.INVALID;
        }
        if (user.isSuspended()) {
            return new VerifyResult.Suspended(user);
        }
        var staleBefore = now.minus(LAST_USED_THROTTLE);
        if (key.getLastUsedAt() == null || key.getLastUsedAt().isBefore(staleBefore)) {
            keys.touchLastUsed(key.getId(), now, staleBefore);
        }
        return new VerifyResult.Valid(new AuthenticatedKey(key.getId(), user));
    }

    public static String sha256Hex(String value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
