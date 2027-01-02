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

import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Per-tenant identity provisioning and two-step fast-path resolution ({@link #findUnchanged}
 * read-only lookup before falling through to {@link #upsert}), with handle sanitization,
 * case-insensitive per-tenant collision suffixing, concurrent-login {@code INSERT ... ON CONFLICT
 * DO NOTHING}, and strictly same-tenant verified-email realm-migration relinking.
 */
@Singleton
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);
    private static final Pattern SAFE_USERNAME = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    public static final int MAX_INVITE_CANDIDATES = 50;
    public static final java.util.Set<String> ALLOWED_THEMES = java.util.Set.of(
            "default", "dark", "orange", "pink", "green", "purple", "red", "cyan",
            "indigo", "teal", "amber", "slate", "mocha", "ocean", "plum", "lime",
            "midnight", "carbon", "forest", "dusk");

    public record ClaimView(
            String subject,
            String username,
            @Nullable String email,
            boolean emailVerified,
            @Nullable String displayName,
            boolean admin
    ) {}

    private final UserRepository users;
    private final SynchronousTransactionManager<Connection> txManager;
    private final MessageIndexHook messageIndex;
    private final boolean linkByVerifiedEmail;

    public UserService(UserRepository users,
                       SynchronousTransactionManager<Connection> txManager,
                       @Nullable MessageIndexHook messageIndex,
                       @Value("${ichat.identity.link-by-verified-email:true}") boolean linkByVerifiedEmail) {
        this.users = users;
        this.txManager = txManager;
        this.messageIndex = messageIndex != null ? messageIndex : MessageIndexHook.NOOP;
        this.linkByVerifiedEmail = linkByVerifiedEmail;
    }

    /**
     * Force a candidate handle into the safe shape: strip {@code @domain} for email-shaped logins,
     * validate the raw local part (no {@code trim()}, so spaces/control characters trigger fallback),
     * or fall back to a deterministic {@code user-<subject-prefix>}.
     */
    public static String sanitizeUsername(@Nullable String candidate, @Nullable String subject) {
        String raw = candidate == null ? "" : candidate;
        String localPart = raw.contains("@") ? raw.substring(0, raw.indexOf('@')) : raw;
        if (SAFE_USERNAME.matcher(localPart).matches()) {
            return localPart;
        }
        String subjPrefix = subject == null ? "anon" : subject.replaceAll("[^A-Za-z0-9]", "");
        if (subjPrefix.length() > 12) {
            subjPrefix = subjPrefix.substring(0, 12);
        }
        if (subjPrefix.isEmpty()) {
            subjPrefix = "anon";
        }
        return "user-" + subjPrefix;
    }

    /**
     * Read-only fast path: returns the existing per-tenant row only when every claim-driven field
     * already matches the token (including {@code admin} and {@code emailVerified}).
     */
    @ReadOnly
    public Optional<User> findUnchanged(long tenantId, ClaimView claims) {
        return users.findByTenantIdAndSubject(tenantId, claims.subject())
                .filter(u -> Objects.equals(u.username(), claims.username())
                        && Objects.equals(u.email(), claims.email())
                        && u.emailVerified() == claims.emailVerified()
                        && Objects.equals(u.displayName(), claims.displayName())
                        && u.admin() == claims.admin());
    }

    public User upsert(long tenantId, ClaimView claims) {
        return txManager.executeWrite(status -> {
            String desiredUsername = sanitizeUsername(claims.username(), claims.subject());
            var existing = users.findByTenantIdAndSubject(tenantId, claims.subject())
                    .or(() -> linkableByVerifiedEmail(tenantId, claims.subject(), claims.email(), claims.emailVerified()));
            if (existing.isPresent()) {
                var row = existing.get();
                String resolvedUsername = uniqueUsername(tenantId, desiredUsername, claims.subject(), row);
                boolean renamed = !Objects.equals(row.username(), resolvedUsername);
                boolean authorIndexChanged = row.username() == null
                        || !row.username().equalsIgnoreCase(resolvedUsername);
                if (!Objects.equals(row.subject(), claims.subject())
                        || renamed
                        || !Objects.equals(row.email(), claims.email())
                        || row.emailVerified() != claims.emailVerified()
                        || !Objects.equals(row.displayName(), claims.displayName())
                        || row.admin() != claims.admin()) {
                    users.updateIdentity(row.id(), claims.subject(), resolvedUsername, claims.email(),
                            claims.emailVerified(), claims.displayName(), claims.admin());
                    if (authorIndexChanged && row.id() != null) {
                        long authorId = row.id();
                        TxCallbacks.afterCommit(status, () -> messageIndex.reindexAuthorMessages(authorId));
                    }
                    return users.findById(row.id()).orElseThrow();
                }
                return row;
            }
            // Untargeted ON CONFLICT DO NOTHING covers BOTH uk_users_tenant_subject AND
            // uk_users_tenant_username_lower.
            User winner = null;
            for (int attempt = 0; attempt < 16; attempt++) {
                String resolvedUsername = attempt < 4
                        ? uniqueUsername(tenantId, desiredUsername, claims.subject(), null)
                        : uniqueUsernameWithSubjectHash(tenantId, desiredUsername, claims.subject(), attempt);
                users.insertIgnore(tenantId, claims.subject(), resolvedUsername, claims.email(),
                        claims.emailVerified(), claims.displayName(), claims.admin(), Instant.now());
                var found = users.findByTenantIdAndSubject(tenantId, claims.subject());
                if (found.isPresent()) {
                    winner = found.get();
                    break;
                }
            }
            if (winner == null) {
                throw new IllegalStateException(
                        "Unable to provision unique username for subject " + claims.subject() + " in tenant " + tenantId);
            }
            if (!Objects.equals(winner.email(), claims.email())
                    || winner.emailVerified() != claims.emailVerified()
                    || !Objects.equals(winner.displayName(), claims.displayName())
                    || winner.admin() != claims.admin()) {
                users.updateIdentity(winner.id(), claims.subject(), winner.username(), claims.email(),
                        claims.emailVerified(), claims.displayName(), claims.admin());
                return users.findById(winner.id()).orElseThrow();
            }
            return winner;
        });
    }

    private Optional<User> linkableByVerifiedEmail(long tenantId, String subject,
                                                   @Nullable String email, boolean emailVerified) {
        if (!linkByVerifiedEmail || !emailVerified || email == null || email.isBlank()) {
            return Optional.empty();
        }
        // Strictly scoped to tenantId — NEVER link a subject across different customer workspaces.
        var candidates = users.findByTenantIdAndEmailIgnoreCase(tenantId, email.trim());
        if (candidates.size() != 1) {
            if (candidates.size() > 1) {
                log.warn("Not linking new subject in tenant {}: {} accounts share verified email (ids {})",
                        tenantId, candidates.size(), candidates.stream().map(User::id).toList());
            }
            return Optional.empty();
        }
        var target = candidates.getFirst();
        log.info("Linking account #{} ({}) in tenant {} to new subject {} by verified email; previous subject {}",
                target.id(), target.username(), tenantId, subject, target.subject());
        return Optional.of(target);
    }

    private String uniqueUsername(long tenantId, String desired, String subject, @Nullable User held) {
        if (held != null && held.username() != null && held.username().equalsIgnoreCase(desired)) {
            return desired;
        }
        var holder = users.findByTenantIdAndUsernameIgnoreCase(tenantId, desired);
        if (holder.isEmpty()
                || Objects.equals(holder.get().subject(), subject)
                || (held != null && Objects.equals(holder.get().id(), held.id()))) {
            return desired;
        }
        if (held != null && held.username() != null
                && held.username().length() > desired.length() + 1
                && held.username().regionMatches(true, 0, desired, 0, desired.length())
                && held.username().charAt(desired.length()) == '-') {
            return held.username();
        }
        String suffix = subject == null ? "x" : subject.replaceAll("[^A-Za-z0-9]", "");
        if (suffix.length() > 6) {
            suffix = suffix.substring(0, 6);
        }
        if (suffix.isEmpty()) {
            suffix = "x";
        }
        String candidate = desired + "-" + suffix;
        int n = 2;
        while (takenByOther(tenantId, candidate, subject, held)) {
            candidate = desired + "-" + suffix + n++;
        }
        return candidate;
    }

    private String uniqueUsernameWithSubjectHash(long tenantId, String desired,
                                                 @Nullable String subject, int attempt) {
        String raw = subject == null ? "" : subject;
        String hex;
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((raw + ":" + attempt).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            hex = String.format("%02x%02x%02x", digest[0], digest[1], digest[2]);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String candidate = desired + "-" + hex;
        int n = 2;
        while (takenByOther(tenantId, candidate, subject, null)) {
            candidate = desired + "-" + hex + n++;
        }
        return candidate;
    }

    private boolean takenByOther(long tenantId, String username, String subject, @Nullable User held) {
        return users.findByTenantIdAndUsernameIgnoreCase(tenantId, username)
                .filter(u -> !Objects.equals(u.subject(), subject)
                        && (held == null || !Objects.equals(u.id(), held.id())))
                .isPresent();
    }

    @ReadOnly
    public User requireById(Long id) {
        return users.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + id));
    }

    @ReadOnly
    public Optional<User> findByIdInTenant(long tenantId, long userId) {
        return users.findByIdAndTenantId(userId, tenantId);
    }

    @ReadOnly
    public User requireByIdInTenant(long tenantId, long id) {
        return users.findByIdAndTenantId(id, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + id));
    }

    @ReadOnly
    public User requireByUsername(long tenantId, String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username is required");
        }
        return users.findByTenantIdAndUsernameIgnoreCase(tenantId, username.trim())
                .orElseThrow(() -> new IllegalArgumentException("Unknown user: " + username.trim()));
    }

    @ReadOnly
    public List<User> findAllByUsernamesIgnoreCase(long tenantId, Collection<String> lowerUsernames) {
        if (lowerUsernames == null || lowerUsernames.isEmpty()) {
            return List.of();
        }
        return users.findByTenantIdAndLowerUsernameIn(tenantId, lowerUsernames);
    }

    @ReadOnly
    public List<User> listByTenant(long tenantId) {
        return users.findByTenantIdOrderByCreatedAtAsc(tenantId);
    }

    @ReadOnly
    public Map<Long, User> findByIdMap(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        var out = new HashMap<Long, User>(ids.size());
        for (User u : users.findByIdIn(ids)) {
            if (u.id() != null) {
                out.put(u.id(), u);
            }
        }
        return out;
    }

    @ReadOnly
    public Map<Long, User> findByIdMapInTenant(long tenantId, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        var out = new HashMap<Long, User>(ids.size());
        for (User u : users.findByTenantIdAndIdIn(tenantId, ids)) {
            if (u.id() != null) {
                out.put(u.id(), u);
            }
        }
        return out;
    }

    @ReadOnly
    public List<User> searchInviteCandidates(long tenantId,
                                             Long channelId,
                                             @Nullable String username,
                                             @Nullable String emailDomain,
                                             boolean recent,
                                             int limit) {
        int capped = Math.min(Math.max(limit, 1), MAX_INVITE_CANDIDATES);
        String userPat = containsPattern(username);
        String domPat = emailDomainPattern(emailDomain);
        return recent
                ? users.searchInviteCandidatesRecent(tenantId, channelId, userPat, domPat, capped)
                : users.searchInviteCandidatesAlpha(tenantId, channelId, userPat, domPat, capped);
    }

    @ReadOnly
    public List<User> searchDirectory(long tenantId,
                                      @Nullable String username,
                                      @Nullable String emailDomain,
                                      boolean recent,
                                      int limit) {
        int capped = Math.min(Math.max(limit, 1), MAX_INVITE_CANDIDATES);
        String userPat = containsPattern(username);
        String domPat = emailDomainPattern(emailDomain);
        return recent
                ? users.searchDirectoryRecent(tenantId, userPat, domPat, capped)
                : users.searchDirectoryAlpha(tenantId, userPat, domPat, capped);
    }

    public static @Nullable String containsPattern(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        return "%" + escapeLike(raw.trim().toLowerCase(Locale.ROOT)) + "%";
    }

    public static @Nullable String emailDomainPattern(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.startsWith("@")) clean = clean.substring(1);
        if (clean.isEmpty()) return null;
        return "%@" + escapeLike(clean) + "%";
    }

    public static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public User updateTheme(User user, @Nullable String theme) {
        if (theme == null || !ALLOWED_THEMES.contains(theme)) {
            throw new PublicBadRequestException("Unknown theme: " + theme);
        }
        return txManager.executeWrite(status -> {
            users.updateTheme(user.id(), theme);
            return users.findById(user.id()).orElseThrow();
        });
    }

    public User chooseZone(User user, @Nullable String rawZone) {
        String normalized;
        if (rawZone == null || rawZone.isBlank()) {
            normalized = null;
        } else {
            String trimmed = rawZone.trim();
            if (!java.time.ZoneId.getAvailableZoneIds().contains(trimmed)) {
                throw new PublicBadRequestException("Unknown time zone: " + trimmed);
            }
            normalized = java.time.ZoneId.of(trimmed).getId();
        }
        return txManager.executeWrite(status -> {
            if (normalized != null) {
                users.updateZoneIdAndDismissPrompt(user.id(), normalized);
            } else {
                users.updateZoneId(user.id(), null);
            }
            return users.findById(user.id()).orElseThrow();
        });
    }

    public User updateTimeFormat(User user, HourCycle hourCycle, DateStyle dateStyle) {
        var hc = hourCycle == null ? HourCycle.AUTO : hourCycle;
        var ds = dateStyle == null ? DateStyle.AUTO : dateStyle;
        return txManager.executeWrite(status -> {
            users.updateTimeFormat(user.id(), hc, ds);
            return users.findById(user.id()).orElseThrow();
        });
    }

    public boolean recordDetectedZone(User user, @Nullable String rawZone) {
        if (rawZone == null || rawZone.isBlank()) return false;
        String trimmed = rawZone.trim();
        if (!java.time.ZoneId.getAvailableZoneIds().contains(trimmed)) return false;
        String normalized = java.time.ZoneId.of(trimmed).getId();
        if (normalized.equals(user.detectedZoneId()) && user.zonePromptDismissed()) {
            return false;
        }
        txManager.executeWrite(status -> {
            users.updateDetectedZone(user.id(), normalized);
            return null;
        });
        return true;
    }

    public void dismissZonePrompt(User user) {
        txManager.executeWrite(status -> {
            users.dismissZonePrompt(user.id());
            return null;
        });
    }

    public void dismissTutorial(User user) {
        txManager.executeWrite(status -> {
            users.dismissTutorial(user.id());
            return null;
        });
    }
}
