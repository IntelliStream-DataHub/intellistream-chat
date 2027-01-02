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

import io.micronaut.context.annotation.Value;
import io.micronaut.core.type.Argument;
import io.micronaut.json.JsonMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure parser for Keycloak 26 OIDC/JWT {@code organization} claims produced by combining
 * {@code oidc-organization-membership-mapper} ({@code addOrganizationId=true},
 * {@code jsonType.label=JSON}) and {@code oidc-organization-group-membership-mapper}.
 *
 * <p>Expected claim shape (requested via {@code scope=organization:*}):
 * <pre>{@code
 * "organization": {
 *   "acme":   { "id": "10000000-0000-4000-8000-000000000001", "groups": ["/workspace-admins"] },
 *   "globex": { "id": "10000000-0000-4000-8000-000000000002", "groups": ["/members"] }
 * }
 * }</pre>
 *
 * <p>Security invariants (fail closed):
 * <ul>
 *   <li>Every entry MUST carry a non-blank immutable Keycloak organization {@code id}; alias-only
 *       arrays (when {@code addOrganizationId} is omitted) or entries without {@code id} are
 *       rejected rather than keying tenants on mutable aliases.</li>
 *   <li>Explicitly disabled entries ({@code enabled=false}) and malformed aliases are ignored.</li>
 *   <li>Relative organization group paths are normalized with a leading {@code /} and no trailing
 *       {@code /} before admin-group comparison.</li>
 * </ul>
 */
@Singleton
public class KeycloakOrgClaimsParser {

    private static final Logger log = LoggerFactory.getLogger(KeycloakOrgClaimsParser.class);
    public static final String ORGANIZATION_CLAIM = "organization";
    public static final String DEFAULT_ADMIN_GROUP = "/workspace-admins";

    private static final Pattern SAFE_ALIAS = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,79}$");
    private static final Pattern NON_SLUG_CHARS = Pattern.compile("[^a-z0-9._-]+");
    private static final int MAX_ALIAS_LEN = 80;
    private static final int MAX_ORG_ID_LEN = 64;
    private static final JsonMapper JSON = JsonMapper.createDefault();
    private static final Argument<Map<String, Object>> JSON_MAP = Argument.mapOf(String.class, Object.class);
    private static final Argument<List<Object>> JSON_LIST = Argument.listOf(Object.class);

    /**
     * Detailed parse result distinguishing a cleanly absent/empty {@code organization} claim
     * ({@code malformed == false}) from a misconfigured or corrupted claim such as alias-only
     * arrays or entries missing {@code id} ({@code malformed == true}).
     */
    public record ParseResult(List<KeycloakOrgMembership> memberships, boolean malformed) {
        public ParseResult {
            memberships = memberships == null ? List.of() : List.copyOf(memberships);
        }
    }

    private final String orgAdminGroup;

    public KeycloakOrgClaimsParser() {
        this(DEFAULT_ADMIN_GROUP);
    }

    @Inject
    public KeycloakOrgClaimsParser(
            @Value("${ichat.security.keycloak.org-admin-group:/workspace-admins}") @Nullable String orgAdminGroup) {
        String normalized = normalizeGroupPath(orgAdminGroup);
        this.orgAdminGroup = normalized != null ? normalized : DEFAULT_ADMIN_GROUP;
    }

    public String orgAdminGroup() {
        return orgAdminGroup;
    }

    /**
     * Checks whether the given organization membership grants workspace-admin privileges using the
     * configured {@code ichat.security.keycloak.org-admin-group}.
     */
    public boolean isOrgAdmin(@Nullable KeycloakOrgMembership membership) {
        return membership != null && membership.isAdmin(orgAdminGroup);
    }

    /**
     * Parses the {@code organization} claim from an OIDC ID token or Bearer JWT claims map.
     */
    public List<KeycloakOrgMembership> parse(@Nullable Map<String, Object> claims) {
        return parseClaims(claims);
    }

    /**
     * Parses the {@code organization} claim with detailed malformation status so callers such as
     * {@link OidcSessionRefreshService} never treat a misconfigured mapper as org removal.
     */
    public ParseResult parseDetailed(@Nullable Map<String, Object> claims) {
        if (claims == null || claims.isEmpty() || !claims.containsKey(ORGANIZATION_CLAIM)) {
            return new ParseResult(List.of(), false);
        }
        return parseOrganizationClaimDetailed(claims.get(ORGANIZATION_CLAIM));
    }

    /**
     * Static pure parser for an OIDC/JWT claims map.
     */
    public static List<KeycloakOrgMembership> parseClaims(@Nullable Map<String, Object> claims) {
        if (claims == null || claims.isEmpty()) {
            return List.of();
        }
        return parseOrganizationClaim(claims.get(ORGANIZATION_CLAIM));
    }

    /**
     * Parses the raw value of the {@code organization} claim, handling standard {@link Map} objects
     * as well as JSON-encoded string edge cases and rejecting alias-only collections fail-closed.
     */
    public static List<KeycloakOrgMembership> parseOrganizationClaim(@Nullable Object rawOrgClaim) {
        return parseOrganizationClaimDetailed(rawOrgClaim).memberships();
    }

    public static ParseResult parseOrganizationClaimDetailed(@Nullable Object rawOrgClaim) {
        if (rawOrgClaim == null) {
            return new ParseResult(List.of(), false);
        }
        Map<?, ?> orgMap = asMap(rawOrgClaim);
        if (orgMap == null) {
            if (rawOrgClaim instanceof Collection<?> col && !col.isEmpty()) {
                log.warn("Ignoring alias-only 'organization' claim ({} entries without organization IDs); "
                        + "enable addOrganizationId=true and jsonType.label=JSON on Keycloak's "
                        + "oidc-organization-membership-mapper.", col.size());
                return new ParseResult(List.of(), true);
            }
            if (rawOrgClaim instanceof Collection<?>) {
                return new ParseResult(List.of(), false);
            }
            return new ParseResult(List.of(), true);
        }
        if (orgMap.isEmpty()) {
            return new ParseResult(List.of(), false);
        }

        // Key by immutable keycloakOrgId to deduplicate deterministically if the same org appears twice.
        var byOrgId = new LinkedHashMap<String, MutableOrg>();
        boolean malformed = false;
        for (Map.Entry<?, ?> entry : orgMap.entrySet()) {
            String alias = normalizeAlias(entry.getKey() == null ? null : entry.getKey().toString());
            if (alias == null) {
                log.warn("Skipping organization claim entry with invalid alias");
                malformed = true;
                continue;
            }
            Map<?, ?> body = asMap(entry.getValue());
            if (body == null) {
                log.warn("Skipping organization '{}' with non-object claim payload", alias);
                malformed = true;
                continue;
            }
            if (isExplicitlyDisabled(body.get("enabled"))) {
                continue;
            }
            String orgId = normalizeOrgId(body.get("id"));
            if (orgId == null) {
                log.warn("Skipping organization '{}' missing required 'id' field; enable "
                        + "addOrganizationId=true on Keycloak's oidc-organization-membership-mapper.", alias);
                malformed = true;
                continue;
            }
            List<String> groups = extractGroups(body.get("groups"));
            var acc = byOrgId.computeIfAbsent(orgId, k -> new MutableOrg(orgId, alias));
            acc.groups.addAll(groups);
        }

        if (byOrgId.isEmpty()) {
            return new ParseResult(List.of(), malformed);
        }
        var result = new ArrayList<KeycloakOrgMembership>(byOrgId.size());
        for (MutableOrg acc : byOrgId.values()) {
            result.add(new KeycloakOrgMembership(acc.orgId, acc.alias, List.copyOf(acc.groups)));
        }
        return new ParseResult(List.copyOf(result), malformed);
    }

    /**
     * Normalizes an organization group path so it always starts with {@code /} and has no trailing
     * {@code /} (unless root). Returns {@code null} for null/blank/invalid inputs.
     */
    public static @Nullable String normalizeGroupPath(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        // Collapse repeated slashes and ensure a single leading slash.
        StringBuilder sb = new StringBuilder(trimmed.length() + 1);
        sb.append('/');
        boolean prevSlash = true;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return null;
            }
            if (c == '/') {
                if (!prevSlash) {
                    sb.append('/');
                    prevSlash = true;
                }
            } else {
                sb.append(c);
                prevSlash = false;
            }
        }
        while (sb.length() > 1 && sb.charAt(sb.length() - 1) == '/') {
            sb.setLength(sb.length() - 1);
        }
        return sb.length() <= 1 ? null : sb.toString();
    }

    /**
     * Normalizes and validates an organization alias/slug to lowercase {@code [a-z0-9._-]}
     * (1..80 chars). Rejects null/blank inputs, control characters, path separators, and {@code ..}
     * traversal segments; collapses benign whitespace or non-ASCII punctuation into hyphens and
     * truncates to 80 characters so valid Keycloak organizations with long or spaced aliases are
     * preserved rather than silently dropped.
     */
    public static @Nullable String normalizeAlias(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.contains("..")) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '/' || c == '\\') {
                return null;
            }
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (SAFE_ALIAS.matcher(lower).matches()) {
            return lower;
        }
        String slug = NON_SLUG_CHARS.matcher(lower).replaceAll("-");
        while (slug.startsWith("-") || slug.startsWith(".") || slug.startsWith("_")) {
            slug = slug.substring(1);
        }
        if (slug.length() > MAX_ALIAS_LEN) {
            slug = slug.substring(0, MAX_ALIAS_LEN);
        }
        while (slug.endsWith("-") || slug.endsWith(".") || slug.endsWith("_")) {
            slug = slug.substring(0, slug.length() - 1);
        }
        if (slug.isEmpty() || slug.contains("..") || !SAFE_ALIAS.matcher(slug).matches()) {
            return null;
        }
        return slug;
    }

    private static @Nullable String normalizeOrgId(@Nullable Object rawId) {
        if (!(rawId instanceof String s)) {
            return null;
        }
        String trimmed = s.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_ORG_ID_LEN) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return null;
            }
        }
        return trimmed;
    }

    private static boolean isExplicitlyDisabled(@Nullable Object rawEnabled) {
        if (rawEnabled instanceof Boolean b) {
            return !b;
        }
        if (rawEnabled instanceof String s) {
            return "false".equalsIgnoreCase(s.trim());
        }
        return false;
    }

    private static @Nullable Map<?, ?> asMap(@Nullable Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return map;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                try {
                    return JSON.readValue(trimmed, JSON_MAP);
                } catch (IOException | RuntimeException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static List<String> extractGroups(@Nullable Object rawGroups) {
        if (rawGroups == null) {
            return List.of();
        }
        var out = new LinkedHashSet<String>();
        if (rawGroups instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof String s) {
                    String path = normalizeGroupPath(s);
                    if (path != null) {
                        out.add(path);
                    }
                }
            }
            return List.copyOf(out);
        }
        if (rawGroups instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                try {
                    List<Object> parsed = JSON.readValue(trimmed, JSON_LIST);
                    if (parsed != null) {
                        for (Object item : parsed) {
                            if (item instanceof String gs) {
                                String path = normalizeGroupPath(gs);
                                if (path != null) {
                                    out.add(path);
                                }
                            }
                        }
                    }
                    return List.copyOf(out);
                } catch (IOException | RuntimeException ignored) {
                    return List.of();
                }
            }
            String single = normalizeGroupPath(trimmed);
            return single != null ? List.of(single) : List.of();
        }
        return List.of();
    }

    private static final class MutableOrg {
        final String orgId;
        final String alias;
        final LinkedHashSet<String> groups = new LinkedHashSet<>();

        MutableOrg(String orgId, String alias) {
            this.orgId = orgId;
            this.alias = alias;
        }
    }
}
