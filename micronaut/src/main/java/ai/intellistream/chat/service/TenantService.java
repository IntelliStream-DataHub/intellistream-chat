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

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.repository.AppSettingsRepository;
import ai.intellistream.chat.repository.TenantRepository;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.KeycloakOrgMembership;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantSummary;
import io.micronaut.context.annotation.Value;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Resolves, provisions, and caches customer {@link Tenant} rows backed by Keycloak Organizations.
 *
 * <p>Maintains short-TTL in-memory lookup caches by {@code keycloakOrgId}, {@code tenantId}, and
 * lower-cased {@code slug}, guarded by a monotonic write version so racing loads cannot
 * re-populate stale entries after an eviction or metadata update, and DB-level tenant deactivation
 * ({@code active = false}) takes effect within the TTL without requiring a restart.
 */
@Singleton
public class TenantService {

    private static final Logger log = LoggerFactory.getLogger(TenantService.class);
    private static final int MAX_SLUG_LEN = 80;
    private static final int MAX_NAME_LEN = 120;
    private static final long DEFAULT_TTL_SECONDS = 60L;

    private record CachedTenant(Tenant tenant, long expiresAtNanos) {
        boolean isLive(long nowNanos) {
            return expiresAtNanos - nowNanos > 0;
        }
    }

    private record CachedOrg(Tenant tenant, String claimedAlias, long expiresAtNanos) {
        boolean isLive(long nowNanos) {
            return expiresAtNanos - nowNanos > 0;
        }
    }

    private final TenantRepository tenantRepository;
    private final AppSettingsRepository appSettingsRepository;
    private final JdbcOperations jdbc;
    private final SynchronousTransactionManager<Connection> txManager;
    private final String defaultOrgId;
    private final long ttlNanos;

    private final ConcurrentHashMap<String, CachedOrg> byOrgId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CachedTenant> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedTenant> bySlug = new ConcurrentHashMap<>();
    private final AtomicLong cacheVersion = new AtomicLong();
    private final Object cacheLock = new Object();

    @Inject
    public TenantService(TenantRepository tenantRepository,
                         AppSettingsRepository appSettingsRepository,
                         JdbcOperations jdbc,
                         SynchronousTransactionManager<Connection> txManager,
                         @Value("${ichat.tenancy.default-org-id:default}") @Nullable String defaultOrgId,
                         @Value("${ichat.cache.tenant-ttl-seconds:60}") long ttlSeconds) {
        this.tenantRepository = tenantRepository;
        this.appSettingsRepository = appSettingsRepository;
        this.jdbc = jdbc;
        this.txManager = txManager;
        this.defaultOrgId = (defaultOrgId == null || defaultOrgId.isBlank())
                ? Tenant.DEFAULT_KEYCLOAK_ORG_ID : defaultOrgId.trim();
        this.ttlNanos = Math.max(1L, ttlSeconds) * 1_000_000_000L;
    }

    public TenantService(TenantRepository tenantRepository,
                         AppSettingsRepository appSettingsRepository,
                         JdbcOperations jdbc,
                         SynchronousTransactionManager<Connection> txManager) {
        this(tenantRepository, appSettingsRepository, jdbc, txManager,
                Tenant.DEFAULT_KEYCLOAK_ORG_ID, DEFAULT_TTL_SECONDS);
    }

    public Tenant requireById(long tenantId) {
        return findById(tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Tenant not found: " + tenantId));
    }

    public Optional<Tenant> findById(long tenantId) {
        long now = System.nanoTime();
        var cached = byId.get(tenantId);
        if (cached != null && cached.isLive(now)) {
            return Optional.of(cached.tenant());
        }
        long ver = cacheVersion.get();
        var loaded = txManager.executeRead(status -> tenantRepository.findById(tenantId));
        loaded.ifPresent(t -> putIfCurrent(t, t.slug().toLowerCase(Locale.ROOT), ver));
        return loaded;
    }

    public Optional<Tenant> findBySlug(@Nullable String slug) {
        if (slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        String key = slug.trim().toLowerCase(Locale.ROOT);
        long now = System.nanoTime();
        var cached = bySlug.get(key);
        if (cached != null && cached.isLive(now)) {
            return Optional.of(cached.tenant());
        }
        long ver = cacheVersion.get();
        var loaded = txManager.executeRead(status -> tenantRepository.findBySlugIgnoreCase(key));
        loaded.ifPresent(t -> putIfCurrent(t, t.slug().toLowerCase(Locale.ROOT), ver));
        return loaded;
    }

    /**
     * Resolves an active tenant by custom host/domain. Fails closed (returns {@link Optional#empty()})
     * if zero or more than one active tenant matches the host.
     */
    @ReadOnly
    public Optional<Tenant> findByDomain(@Nullable String host) {
        String normalized = normalizeHost(host);
        if (normalized == null) {
            return Optional.empty();
        }
        long ver = cacheVersion.get();
        var matches = tenantRepository.findAllByDomainIgnoreCase(normalized).stream()
                .filter(Tenant::active)
                .toList();
        if (matches.size() != 1) {
            if (matches.size() > 1) {
                log.warn("Ambiguous tenant domain '{}': {} active tenants match; refusing to pick one",
                        normalized, matches.size());
            }
            return Optional.empty();
        }
        var tenant = matches.getFirst();
        putIfCurrent(tenant, tenant.slug().toLowerCase(Locale.ROOT), ver);
        return Optional.of(tenant);
    }

    /**
     * Resolves or auto-provisions the {@link Tenant} row (and its initial {@code app_settings} row)
     * for a Keycloak Organization membership from an OIDC/JWT claim.
     */
    public Tenant ensureFromKeycloakOrg(KeycloakOrgMembership membership) {
        Objects.requireNonNull(membership, "membership");
        String orgId = membership.keycloakOrgId();
        String desiredSlug = membership.alias().toLowerCase(Locale.ROOT);

        long nowNanos = System.nanoTime();
        var cached = byOrgId.get(orgId);
        if (cached != null && cached.isLive(nowNanos) && cached.claimedAlias().equals(desiredSlug)) {
            return cached.tenant();
        }

        return txManager.executeWrite(status -> {
            Instant now = Instant.now();
            var existing = tenantRepository.findByKeycloakOrgId(orgId);
            if (existing.isEmpty()) {
                existing = tryRelinkDefaultTenant(orgId, desiredSlug, now);
            }
            Tenant tenant;
            if (existing.isPresent()) {
                tenant = existing.get();
                if (!tenant.slug().equalsIgnoreCase(desiredSlug)) {
                    var slugHolder = tenantRepository.findBySlugIgnoreCase(desiredSlug);
                    if (slugHolder.isEmpty() || Objects.equals(slugHolder.get().id(), tenant.id())) {
                        // Update ONLY slug and updated_at so a concurrent DB-level deactivation
                        // (active = false) is never overwritten.
                        updateSlugOnly(tenant.id(), desiredSlug, now);
                        tenant = tenantRepository.findById(tenant.id()).orElse(tenant);
                    }
                }
            } else {
                String name = humanizeSlug(desiredSlug);
                tenant = insertTenantHandlingSlugCollision(orgId, desiredSlug, name, now);
            }
            appSettingsRepository.insertIgnore(tenant.id(), tenant.name(), now);
            Tenant finalTenant = tenant;
            TxCallbacks.afterCommit(status, () -> cachePutAfterWrite(finalTenant, desiredSlug));
            return finalTenant;
        });
    }

    /**
     * Resolves every Keycloak Organization membership into active {@link TenantSummary} entries,
     * preserving claim order and evaluating per-organization admin privileges via {@code parser}.
     */
    public List<TenantSummary> resolveAvailableTenants(@Nullable List<KeycloakOrgMembership> memberships,
                                                       KeycloakOrgClaimsParser parser) {
        if (memberships == null || memberships.isEmpty()) {
            return List.of();
        }
        var out = new ArrayList<TenantSummary>(memberships.size());
        for (var membership : memberships) {
            var tenant = ensureFromKeycloakOrg(membership);
            if (!tenant.active() || tenant.id() == null) {
                continue;
            }
            out.add(new TenantSummary(
                    tenant.id(),
                    tenant.slug(),
                    tenant.keycloakOrgId(),
                    tenant.name(),
                    parser.isOrgAdmin(membership)));
        }
        return List.copyOf(out);
    }

    public void evictCache(long tenantId) {
        synchronized (cacheLock) {
            cacheVersion.incrementAndGet();
            var removed = byId.remove(tenantId);
            if (removed != null) {
                var t = removed.tenant();
                byOrgId.remove(t.keycloakOrgId());
                bySlug.remove(t.slug().toLowerCase(Locale.ROOT));
            } else {
                byOrgId.values().removeIf(c -> Objects.equals(c.tenant().id(), tenantId));
                bySlug.values().removeIf(c -> Objects.equals(c.tenant().id(), tenantId));
            }
        }
    }

    public void clearCache() {
        synchronized (cacheLock) {
            cacheVersion.incrementAndGet();
            byOrgId.clear();
            byId.clear();
            bySlug.clear();
        }
    }

    /**
     * Relinks the V22-seeded default workspace row ({@code keycloak_org_id = 'default'}) to its
     * real Keycloak organization UUID at most once, guarded by
     * {@code WHERE id = ? AND keycloak_org_id = 'default'} so concurrent logins cannot overwrite
     * each other. When {@code ichat.tenancy.default-org-id} is explicitly configured to a non-default
     * value, ONLY that configured org (by UUID or alias) is eligible — never an unrelated org
     * aliased {@code default}.
     */
    private Optional<Tenant> tryRelinkDefaultTenant(String orgId, String desiredSlug, Instant now) {
        boolean explicitConfig = !Tenant.DEFAULT_KEYCLOAK_ORG_ID.equals(defaultOrgId);
        boolean eligible = explicitConfig
                ? (defaultOrgId.equals(orgId) || defaultOrgId.equalsIgnoreCase(desiredSlug))
                : Tenant.DEFAULT_SLUG.equalsIgnoreCase(desiredSlug);
        if (!eligible) {
            return Optional.empty();
        }
        var seeded = tenantRepository.findByKeycloakOrgId(Tenant.DEFAULT_KEYCLOAK_ORG_ID);
        if (seeded.isEmpty()) {
            return Optional.empty();
        }
        var row = seeded.get();
        String nextName = Tenant.DEFAULT_SLUG.equalsIgnoreCase(row.slug())
                && !Tenant.DEFAULT_SLUG.equalsIgnoreCase(desiredSlug)
                ? humanizeSlug(desiredSlug)
                : row.name();
        int updated = jdbc.prepareStatement(
                "UPDATE tenants SET keycloak_org_id = ?, slug = ?, name = ?, domain = ?, updated_at = ? "
                        + "WHERE id = ? AND keycloak_org_id = ?",
                ps -> {
                    ps.setString(1, orgId);
                    ps.setString(2, desiredSlug);
                    ps.setString(3, nextName);
                    if (row.domain() == null) {
                        ps.setNull(4, Types.VARCHAR);
                    } else {
                        ps.setString(4, row.domain());
                    }
                    ps.setTimestamp(5, Timestamp.from(now));
                    ps.setLong(6, row.id());
                    ps.setString(7, Tenant.DEFAULT_KEYCLOAK_ORG_ID);
                    return ps.executeUpdate();
                });
        if (updated == 0) {
            // Another concurrent transaction already relinked the seeded row.
            return tenantRepository.findByKeycloakOrgId(orgId);
        }
        log.info("Relinked seeded default tenant #{} to Keycloak organization '{}' (slug '{}')",
                row.id(), orgId, desiredSlug);
        return tenantRepository.findById(row.id());
    }

    private void updateSlugOnly(long tenantId, String slug, Instant now) {
        jdbc.prepareStatement(
                "UPDATE tenants SET slug = ?, updated_at = ? WHERE id = ?",
                ps -> {
                    ps.setString(1, slug);
                    ps.setTimestamp(2, Timestamp.from(now));
                    ps.setLong(3, tenantId);
                    return ps.executeUpdate();
                });
    }

    private Tenant insertTenantHandlingSlugCollision(String orgId, String desiredSlug, String name, Instant now) {
        for (int attempt = 0; attempt < 8; attempt++) {
            String candidateSlug = attempt == 0 ? desiredSlug : disambiguatedSlug(desiredSlug, orgId, attempt);
            tenantRepository.insertIgnore(orgId, candidateSlug, name, null, now);
            var found = tenantRepository.findByKeycloakOrgId(orgId);
            if (found.isPresent()) {
                return found.get();
            }
        }
        throw new IllegalStateException("Unable to provision tenant for Keycloak organization " + orgId);
    }

    private void putIfCurrent(Tenant tenant, String claimedAlias, long expectedVersion) {
        if (tenant.id() == null) return;
        synchronized (cacheLock) {
            if (cacheVersion.get() != expectedVersion) return;
            indexTenant(tenant, claimedAlias, System.nanoTime() + ttlNanos);
        }
    }

    private void cachePutAfterWrite(Tenant tenant, String claimedAlias) {
        if (tenant.id() == null) return;
        synchronized (cacheLock) {
            cacheVersion.incrementAndGet();
            var prev = byId.get(tenant.id());
            if (prev != null) {
                var prevTenant = prev.tenant();
                byOrgId.remove(prevTenant.keycloakOrgId());
                bySlug.remove(prevTenant.slug().toLowerCase(Locale.ROOT));
            }
            indexTenant(tenant, claimedAlias, System.nanoTime() + ttlNanos);
        }
    }

    private void indexTenant(Tenant tenant, String claimedAlias, long expiresAtNanos) {
        var entry = new CachedTenant(tenant, expiresAtNanos);
        byId.put(tenant.id(), entry);
        byOrgId.put(tenant.keycloakOrgId(), new CachedOrg(tenant, claimedAlias, expiresAtNanos));
        bySlug.put(tenant.slug().toLowerCase(Locale.ROOT), entry);
    }

    static String humanizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return "Workspace";
        }
        String[] parts = slug.trim().split("[-_.]+");
        var sb = new StringBuilder(slug.length());
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) {
                sb.append(part.substring(1));
            }
        }
        String result = sb.isEmpty() ? slug.trim() : sb.toString();
        return result.length() <= MAX_NAME_LEN ? result : result.substring(0, MAX_NAME_LEN);
    }

    private static String disambiguatedSlug(String baseSlug, String orgId, int attempt) {
        String hex;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((orgId + ":" + attempt).getBytes(StandardCharsets.UTF_8));
            hex = String.format("%02x%02x%02x", digest[0], digest[1], digest[2]);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String suffix = "-" + hex;
        int maxBase = MAX_SLUG_LEN - suffix.length();
        String prefix = baseSlug.length() > maxBase ? baseSlug.substring(0, maxBase) : baseSlug;
        return prefix + suffix;
    }

    private static @Nullable String normalizeHost(@Nullable String rawHost) {
        if (rawHost == null || rawHost.isBlank()) return null;
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        int colon = h.indexOf(':');
        if (colon >= 0) {
            h = h.substring(0, colon);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h.isEmpty() ? null : h;
    }
}
