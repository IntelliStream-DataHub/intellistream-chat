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
import io.micronaut.data.exceptions.DataAccessException;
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
import java.sql.SQLException;
import java.sql.Savepoint;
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
            Connection conn = status.getConnection();
            Instant now = Instant.now();
            var existing = tenantRepository.findByKeycloakOrgId(orgId);
            if (existing.isEmpty()) {
                existing = tryRelinkDefaultTenant(conn, orgId, desiredSlug, now);
            } else if (!Tenant.DEFAULT_KEYCLOAK_ORG_ID.equals(defaultOrgId)
                    && defaultOrgId.equals(orgId)
                    && !Objects.equals(existing.get().id(), Tenant.DEFAULT_TENANT_ID)
                    && tenantRepository.findByKeycloakOrgId(Tenant.DEFAULT_KEYCLOAK_ORG_ID).isPresent()) {
                log.warn("Configured ichat.tenancy.default-org-id='{}' already resolved to tenant #{} "
                                + "(slug '{}') while the seeded default tenant #{} remains unlinked; "
                                + "migrated V21 data stays on tenant #{} until manually consolidated.",
                        defaultOrgId, existing.get().id(), existing.get().slug(),
                        Tenant.DEFAULT_TENANT_ID, Tenant.DEFAULT_TENANT_ID);
            }
            Tenant tenant;
            if (existing.isPresent()) {
                tenant = existing.get();
                if (!tenant.slug().equalsIgnoreCase(desiredSlug)) {
                    var slugHolder = tenantRepository.findBySlugIgnoreCase(desiredSlug);
                    if (slugHolder.isEmpty() || Objects.equals(slugHolder.get().id(), tenant.id())) {
                        // Update ONLY slug and updated_at so a concurrent DB-level deactivation
                        // (active = false) is never overwritten. Isolate the UPDATE behind a JDBC
                        // savepoint so a concurrent uk_tenants_slug_lower violation (23505) can be
                        // rolled back without leaving the PostgreSQL transaction in 25P02 aborted
                        // state for the subsequent app_settings insert.
                        if (tryUpdateSlugOnly(conn, tenant.id(), desiredSlug, now)) {
                            tenant = tenantRepository.findById(tenant.id()).orElse(tenant);
                        }
                    }
                }
            } else {
                String name = humanizeSlug(desiredSlug);
                tenant = insertTenantHandlingSlugCollision(orgId, desiredSlug, name, now);
                warnIfDefaultTenantStillUnlinked(tenant, orgId, desiredSlug);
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
     * each other.
     *
     * <p><strong>Security invariant:</strong> Relinking requires an explicit opt-in via
     * {@code ichat.tenancy.default-org-id} set to the target organization's <em>immutable Keycloak
     * organization UUID</em> ({@code defaultOrgId.equals(orgId)}). Mutable aliases/slugs are never
     * matched, and the unconfigured default ({@code "default"}) never auto-relinks an arbitrary
     * organization aliased {@code "default"} onto migrated V21 single-tenant data.
     */
    private Optional<Tenant> tryRelinkDefaultTenant(Connection conn, String orgId, String desiredSlug, Instant now) {
        boolean explicitConfig = !Tenant.DEFAULT_KEYCLOAK_ORG_ID.equals(defaultOrgId);
        if (!explicitConfig || !defaultOrgId.equals(orgId)) {
            return Optional.empty();
        }
        var seeded = tenantRepository.findByKeycloakOrgId(Tenant.DEFAULT_KEYCLOAK_ORG_ID);
        if (seeded.isEmpty()) {
            return Optional.empty();
        }
        var row = seeded.get();
        String targetSlug = resolveRelinkSlug(row, orgId, desiredSlug);
        String actualSlug = targetSlug;
        String nextName = Tenant.DEFAULT_SLUG.equalsIgnoreCase(row.slug())
                && !Tenant.DEFAULT_SLUG.equalsIgnoreCase(desiredSlug)
                ? humanizeSlug(desiredSlug)
                : row.name();
        int updated;
        Savepoint sp = setSavepoint(conn, "relink_slug");
        try {
            updated = executeRelinkUpdate(row, orgId, targetSlug, nextName, now);
            releaseSavepointQuietly(conn, sp);
        } catch (DataAccessException ex) {
            // Concurrent slug collision on uk_tenants_slug_lower: roll back the savepoint so the
            // PostgreSQL transaction exits 25P02 aborted state, then retry keeping the seeded slug
            // (which this row already owns).
            rollbackAndReleaseSavepoint(conn, sp);
            actualSlug = row.slug();
            log.warn("Slug '{}' collided while relinking default tenant #{} to org '{}'; "
                            + "keeping existing slug '{}': {}",
                    targetSlug, row.id(), orgId, actualSlug, ex.getMessage());
            updated = executeRelinkUpdate(row, orgId, actualSlug, nextName, now);
        }
        if (updated == 0) {
            // Another concurrent transaction already relinked the seeded row.
            return tenantRepository.findByKeycloakOrgId(orgId);
        }
        log.info("Relinked seeded default tenant #{} to Keycloak organization '{}' (slug '{}')",
                row.id(), orgId, actualSlug);
        return tenantRepository.findById(row.id());
    }

    private void warnIfDefaultTenantStillUnlinked(Tenant provisioned, String orgId, String desiredSlug) {
        if (Objects.equals(provisioned.id(), Tenant.DEFAULT_TENANT_ID)) {
            return;
        }
        if (tenantRepository.findByKeycloakOrgId(Tenant.DEFAULT_KEYCLOAK_ORG_ID).isEmpty()) {
            return;
        }
        if (Tenant.DEFAULT_KEYCLOAK_ORG_ID.equals(defaultOrgId)) {
            log.warn("Provisioned new tenant #{} (slug '{}', org '{}') while seeded default tenant #{} "
                            + "remains unlinked; if upgrading from single-tenant V21, set "
                            + "ICHAT_DEFAULT_ORG_ID to the organization's immutable Keycloak UUID.",
                    provisioned.id(), provisioned.slug(), orgId, Tenant.DEFAULT_TENANT_ID);
        } else if (defaultOrgId.equalsIgnoreCase(desiredSlug)) {
            log.warn("Provisioned new tenant #{} (slug '{}', org '{}') while seeded default tenant #{} "
                            + "remains unlinked; configured ichat.tenancy.default-org-id='{}' matches "
                            + "the organization's mutable alias rather than its immutable Keycloak UUID "
                            + "'{}' — relinking requires the UUID.",
                    provisioned.id(), provisioned.slug(), orgId, Tenant.DEFAULT_TENANT_ID, defaultOrgId, orgId);
        } else {
            log.warn("Provisioned new tenant #{} (slug '{}', org '{}') while seeded default tenant #{} "
                            + "remains unlinked (configured ichat.tenancy.default-org-id='{}').",
                    provisioned.id(), provisioned.slug(), orgId, Tenant.DEFAULT_TENANT_ID, defaultOrgId);
        }
    }

    private boolean tryUpdateSlugOnly(Connection conn, long tenantId, String desiredSlug, Instant now) {
        Savepoint sp = setSavepoint(conn, "slug_rename");
        try {
            updateSlugOnly(tenantId, desiredSlug, now);
            releaseSavepointQuietly(conn, sp);
            return true;
        } catch (DataAccessException ex) {
            rollbackAndReleaseSavepoint(conn, sp);
            log.warn("Skipping slug rename for tenant #{} to '{}' due to concurrent collision: {}",
                    tenantId, desiredSlug, ex.getMessage());
            return false;
        }
    }

    private static Savepoint setSavepoint(Connection conn, String name) {
        try {
            return conn.setSavepoint(name);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create JDBC savepoint " + name, e);
        }
    }

    private static void releaseSavepointQuietly(Connection conn, @Nullable Savepoint sp) {
        if (sp == null) return;
        try {
            conn.releaseSavepoint(sp);
        } catch (SQLException e) {
            log.debug("Ignoring savepoint release error: {}", e.getMessage());
        }
    }

    private static void rollbackAndReleaseSavepoint(Connection conn, @Nullable Savepoint sp) {
        if (sp == null) return;
        try {
            conn.rollback(sp);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to rollback JDBC savepoint", e);
        }
        releaseSavepointQuietly(conn, sp);
    }

    private String resolveRelinkSlug(Tenant seededRow, String orgId, String desiredSlug) {
        var holder = tenantRepository.findBySlugIgnoreCase(desiredSlug);
        if (holder.isEmpty() || Objects.equals(holder.get().id(), seededRow.id())) {
            return desiredSlug;
        }
        for (int attempt = 1; attempt <= 8; attempt++) {
            String candidate = disambiguatedSlug(desiredSlug, orgId, attempt);
            var cHolder = tenantRepository.findBySlugIgnoreCase(candidate);
            if (cHolder.isEmpty() || Objects.equals(cHolder.get().id(), seededRow.id())) {
                log.warn("Slug '{}' already held by tenant #{}; relinking default tenant #{} to org '{}' "
                                + "using disambiguated slug '{}'",
                        desiredSlug, holder.get().id(), seededRow.id(), orgId, candidate);
                return candidate;
            }
        }
        log.warn("Slug '{}' already held by tenant #{}; keeping seeded slug '{}' while relinking "
                        + "default tenant #{} to org '{}'",
                desiredSlug, holder.get().id(), seededRow.slug(), seededRow.id(), orgId);
        return seededRow.slug();
    }

    private int executeRelinkUpdate(Tenant row, String orgId, String slug, String name, Instant now) {
        return jdbc.prepareStatement(
                "UPDATE tenants SET keycloak_org_id = ?, slug = ?, name = ?, domain = ?, updated_at = ? "
                        + "WHERE id = ? AND keycloak_org_id = ?",
                ps -> {
                    ps.setString(1, orgId);
                    ps.setString(2, slug);
                    ps.setString(3, name);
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
