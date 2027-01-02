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
import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ApiKeyRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Per-tenant personal API keys ({@code ichat_} prefix, 256 bits CSPRNG entropy, stored only as
 * SHA-256 hex). Each key is bound strictly to one {@code (tenantId, userId)} pair; verification
 * checks active tenant status, key-to-owner tenant equality, and account suspension.
 */
@Singleton
public class ApiKeyService {

    public static final String TOKEN_PREFIX = "ichat_";
    public static final Set<Integer> ALLOWED_DAYS = Set.of(1, 7, 30);
    private static final int ENTROPY_BYTES = 32;
    private static final int PREFIX_LEN = 12;
    // 32 random bytes base64url without padding = 43 characters.
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^ichat_[A-Za-z0-9_-]{43}$");

    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    public record CreatedKey(ApiKey key, String rawToken) {}

    public sealed interface VerifyResult {
        record Valid(ApiKey key, User owner, Tenant tenant) implements VerifyResult {}
        record Suspended(User owner) implements VerifyResult {}
        enum Invalid implements VerifyResult { INSTANCE }
    }

    private final ApiKeyRepository keys;
    private final UserRepository users;
    private final TenantService tenants;
    private final boolean enabled;
    private final int maxActivePerUser;

    public ApiKeyService(ApiKeyRepository keys,
                         UserRepository users,
                         TenantService tenants,
                         @Value("${ichat.api-keys.enabled:true}") boolean enabled,
                         @Value("${ichat.api-keys.max-active-per-user:10}") int maxActivePerUser) {
        this.keys = keys;
        this.users = users;
        this.tenants = tenants;
        this.enabled = enabled;
        this.maxActivePerUser = maxActivePerUser;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public static boolean looksLikeApiKey(String rawToken) {
        return rawToken != null && TOKEN_PATTERN.matcher(rawToken).matches();
    }

    @Transactional
    public CreatedKey create(User owner, String rawName, int lifetimeDays) {
        Objects.requireNonNull(owner, "owner");
        return create(owner.tenantId(), owner.id(), rawName, lifetimeDays);
    }

    @Transactional
    public CreatedKey create(long tenantId, Long userId, String rawName, int lifetimeDays) {
        return create(tenantId, userId, rawName, lifetimeDays, null);
    }

    /**
     * Creates a tenant-scoped personal API key after acquiring {@code FOR UPDATE} on the owner's
     * {@code users} row. When {@code lockedPreInsertCheck} is provided, it executes inside the
     * transaction immediately after acquiring that row lock (serializing against concurrent
     * {@code BanService.revokeCredentials} calls that set the forced-revalidation mark under the
     * same row lock).
     */
    @Transactional
    public CreatedKey create(long tenantId, Long userId, String rawName, int lifetimeDays,
                             @Nullable Runnable lockedPreInsertCheck) {
        if (!enabled) {
            throw new PublicBadRequestException("Personal API keys are disabled");
        }
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || name.length() > 80) {
            throw new PublicBadRequestException("API key name must be 1–80 characters");
        }
        if (!ALLOWED_DAYS.contains(lifetimeDays)) {
            throw new PublicBadRequestException("API key lifetime must be 1, 7, or 30 days");
        }
        users.findByIdAndTenantIdForUpdate(userId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));
        if (lockedPreInsertCheck != null) {
            lockedPreInsertCheck.run();
        }
        Instant now = Instant.now();
        if (keys.countActiveByTenantIdAndUserId(tenantId, userId, now) >= maxActivePerUser) {
            throw new PublicBadRequestException("Maximum active API keys reached (" + maxActivePerUser + ")");
        }
        byte[] entropy = new byte[ENTROPY_BYTES];
        RNG.nextBytes(entropy);
        String token = TOKEN_PREFIX + B64_URL.encodeToString(entropy);
        String prefix = token.substring(0, Math.min(PREFIX_LEN, token.length()));
        String hash = sha256Hex(token);
        var saved = keys.save(ApiKey.createNew(tenantId, userId, name, prefix, hash,
                now.plus(Duration.ofDays(lifetimeDays))));
        return new CreatedKey(saved, token);
    }

    @Transactional
    public VerifyResult verify(String rawToken) {
        if (!enabled || !looksLikeApiKey(rawToken)) {
            return VerifyResult.Invalid.INSTANCE;
        }
        var found = keys.findByKeyHash(sha256Hex(rawToken));
        if (found.isEmpty()) {
            return VerifyResult.Invalid.INSTANCE;
        }
        var key = found.get();
        Instant now = Instant.now();
        if (!key.isActiveAt(now)) {
            return VerifyResult.Invalid.INSTANCE;
        }
        var owner = users.findById(key.userId()).orElse(null);
        if (owner == null || !Objects.equals(owner.tenantId(), key.tenantId())) {
            return VerifyResult.Invalid.INSTANCE;
        }
        var tenant = tenants.findById(key.tenantId()).orElse(null);
        if (tenant == null || !tenant.active()) {
            return VerifyResult.Invalid.INSTANCE;
        }
        if (owner.isSuspended()) {
            return new VerifyResult.Suspended(owner);
        }
        if (key.lastUsedAt() == null || key.lastUsedAt().isBefore(now.minusSeconds(60))) {
            keys.touchLastUsed(key.id(), now);
        }
        return new VerifyResult.Valid(key, owner, tenant);
    }

    public List<ApiKey> listForUser(long tenantId, Long userId) {
        return keys.findByTenantIdAndUserIdOrderByCreatedAtDesc(tenantId, userId);
    }

    public List<ApiKey> listForUser(Long userId) {
        return keys.findByUserIdOrderByCreatedAtDesc(userId);
    }

    @Transactional
    public void revoke(long tenantId, Long userId, Long keyId) {
        if (keys.revokeForTenant(keyId, tenantId, userId, Instant.now()) == 0) {
            throw new ResourceNotFoundException("API key not found: " + keyId);
        }
    }

    @Transactional
    public void revoke(Long userId, Long keyId) {
        if (keys.revoke(keyId, userId, Instant.now()) == 0) {
            throw new ResourceNotFoundException("API key not found: " + keyId);
        }
    }

    @Transactional
    public long revokeAllForUser(long tenantId, long userId) {
        return keys.revokeAllForTenantUser(tenantId, userId, Instant.now());
    }

    @Transactional
    public long revokeAllForUser(Long userId) {
        return keys.revokeAllForUser(userId, Instant.now());
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
