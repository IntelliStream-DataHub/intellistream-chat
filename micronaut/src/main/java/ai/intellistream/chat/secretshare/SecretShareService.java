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

package ai.intellistream.chat.secretshare;

import ai.intellistream.chat.domain.SecretAudience;
import ai.intellistream.chat.domain.SecretShare;
import ai.intellistream.chat.domain.SecretState;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.paste.MarkdownEscape;
import ai.intellistream.chat.repository.SecretShareRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.DirectNoticeService;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Per-tenant one-time secrets: create, status, open once, revoke, and list.
 *
 * <p>All operations run against the primary DB and enforce three strict tenant-isolation invariants:
 * <ul>
 *   <li><strong>Secret-owned public-sharing policy:</strong> {@link #status} and {@link #open}
 *       evaluate {@code settings.publicSecretsAllowed(s.tenantId())} using the <em>secret's own</em>
 *       tenant ID, so turning off public secrets in a workspace immediately downgrades waiting
 *       {@link SecretAudience#ANYONE} links in that workspace regardless of which tenant (if any)
 *       the viewer is signed into.</li>
 *   <li><strong>Same-tenant {@link SecretAudience#SIGNED_IN} boundary:</strong> {@link #guard}
 *       requires {@code viewerTenantId != null && Objects.equals(viewerTenantId, s.tenantId())}
 *       whenever the effective audience is {@code SIGNED_IN}, refusing both anonymous viewers and
 *       users authenticated to a <em>different</em> workspace with {@link Outcome.SignInRequired}.</li>
 *   <li><strong>Cross-tenant {@link SecretAudience#ANYONE} opener anonymization:</strong> when a
 *       user signed into a <em>different</em> workspace opens an {@code ANYONE} secret, {@link #open}
 *       records only {@code (openedIp, openedClient)} and leaves {@code (openedById, openedByName)}
 *       null so cross-tenant user IDs and handles never leak into the creator's tenant or receipt.</li>
 * </ul>
 */
@Singleton
public class SecretShareService {

    public static final int MAX_LABEL_CHARS = 80;
    private static final int PAGE_SIZE = 50;

    private final SecretShareRepository repo;
    private final UserRepository users;
    private final AppSettingsService settings;
    private final DirectNoticeService notices;
    private final SecretShareProperties props;

    public SecretShareService(SecretShareRepository repo,
                              UserRepository users,
                              AppSettingsService settings,
                              DirectNoticeService notices,
                              SecretShareProperties props) {
        this.repo = repo;
        this.users = users;
        this.settings = settings;
        this.notices = notices;
        this.props = props;
    }

    public sealed interface Outcome<T> {
        record Ok<T>(T value) implements Outcome<T> {}
        record NotFound<T>() implements Outcome<T> {}
        record SignInRequired<T>() implements Outcome<T> {}
        record Gone<T>(SecretState state, Instant endedAt) implements Outcome<T> {}
    }

    public record Preview(String creatorName, Instant expiresAt, SecretAudience audience, int displaySeconds) {}

    public record Opened(byte[] payload, int displaySeconds) {}

    @Serdeable
    public record Created(String publicId, Instant expiresAt) {}

    @Serdeable
    public record SecretView(String publicId, @Nullable String label, SecretState state, SecretAudience audience,
                             Instant createdAt, Instant expiresAt, @Nullable Instant openedAt,
                             @Nullable String openedByName, boolean openedAnonymously,
                             @Nullable String openedIp, @Nullable String openedClient,
                             @Nullable Instant revokedAt) {

        static SecretView of(SecretShare s, Instant now) {
            return new SecretView(s.publicId(), s.label(), s.state(now), s.audience(),
                    s.createdAt(), s.expiresAt(), s.openedAt(), s.openedByName(),
                    s.openedAnonymously(), s.openedIp(), s.openedClient(), s.revokedAt());
        }
    }

    public record SecretSlice(List<SecretView> items, int page, boolean hasMore) {}

    @Transactional
    public Created create(User creator, String payload, String verifier, @Nullable String label,
                          @Nullable Duration lifetime, @Nullable SecretAudience audience, Instant now) {
        Objects.requireNonNull(creator);
        long tenantId = creator.tenantId();
        if (lifetime == null || !props.getLifetimes().contains(lifetime)) {
            throw new PublicBadRequestException("Choose one of the offered lifetimes.");
        }
        var chosenAudience = audience == null ? SecretAudience.SIGNED_IN : audience;
        if (chosenAudience == SecretAudience.ANYONE && !settings.publicSecretsAllowed(tenantId)) {
            throw new PublicBadRequestException(
                    "Secrets for people without an account are switched off in this workspace.");
        }
        byte[] ciphertext;
        byte[] verifierHash;
        try {
            ciphertext = SecretCodec.decodePayload(payload, props.getMaxPlaintextBytes());
            verifierHash = SecretCodec.verifierHash(verifier);
        } catch (IllegalArgumentException e) {
            throw new PublicBadRequestException("The secret could not be accepted: " + e.getMessage() + ".");
        }
        if (repo.countWaitingByTenantIdAndCreator(tenantId, creator.id(), now) >= props.getMaxWaitingPerUser()) {
            throw new PublicBadRequestException("You already have " + props.getMaxWaitingPerUser()
                    + " secrets waiting to be opened. Revoke one before sharing another.");
        }
        var share = repo.save(SecretShare.createNew(tenantId, SecretCodec.newPublicId(), creator.id(),
                normaliseLabel(label), ciphertext, verifierHash, chosenAudience, now, now.plus(lifetime)));
        return new Created(share.publicId(), share.expiresAt());
    }

    @Transactional
    public SecretSlice list(User creator, int page, Instant now) {
        int safePage = Math.max(page, 0);
        long offset = (long) safePage * PAGE_SIZE;
        var rows = repo.findPageByTenantIdAndCreator(creator.tenantId(), creator.id(), PAGE_SIZE + 1, offset);
        boolean hasMore = rows.size() > PAGE_SIZE;
        var slice = hasMore ? rows.subList(0, PAGE_SIZE) : rows;
        var items = slice.stream().map(s -> SecretView.of(s, now)).toList();
        return new SecretSlice(items, safePage, hasMore);
    }

    @Transactional
    public SecretView revoke(User creator, String publicId, Instant now) {
        var share = SecretCodec.isPublicId(publicId)
                ? repo.findByPublicIdForUpdate(publicId)
                : Optional.<SecretShare>empty();
        if (share.isEmpty()
                || !Objects.equals(share.get().tenantId(), creator.tenantId())
                || !share.get().creatorId().equals(creator.id())) {
            throw new ResourceNotFoundException("Secret not found");
        }
        var s = share.get();
        if (s.state(now) == SecretState.WAITING) {
            repo.markRevoked(s.id(), now);
            s = repo.findByPublicId(publicId).orElse(s);
        }
        return SecretView.of(s, now);
    }

    @Transactional
    public Outcome<Preview> status(String publicId, @Nullable String verifier,
                                   @Nullable Long viewerTenantId, Instant now) {
        var share = SecretCodec.isPublicId(publicId)
                ? repo.findByPublicId(publicId)
                : Optional.<SecretShare>empty();
        var refusal = guard(share, verifier, viewerTenantId, now);
        if (refusal != null) return cast(refusal);
        var s = share.get();
        boolean publicAllowed = settings.publicSecretsAllowed(s.tenantId());
        var creator = users.findById(s.creatorId()).orElse(null);
        String creatorName = creator == null ? "Someone" : displayName(creator);
        return new Outcome.Ok<>(new Preview(creatorName, s.expiresAt(),
                s.effectiveAudience(publicAllowed), props.getDisplaySeconds()));
    }

    @Transactional
    public Outcome<Preview> status(String publicId, @Nullable String verifier,
                                   @Nullable User viewer, Instant now) {
        return status(publicId, verifier, viewer == null ? null : viewer.tenantId(), now);
    }

    @Transactional
    public Outcome<Opened> open(String publicId, @Nullable String verifier, SecretShare.Opener opener, Instant now) {
        Objects.requireNonNull(opener);
        var share = SecretCodec.isPublicId(publicId)
                ? repo.findByPublicIdForUpdate(publicId)
                : Optional.<SecretShare>empty();
        Long openerTenantId = opener.user() == null ? null : opener.user().tenantId();
        var refusal = guard(share, verifier, openerTenantId, now);
        if (refusal != null) return cast(refusal);
        var s = share.get();
        byte[] payload = s.payload();
        if (payload == null) {
            return new Outcome.Gone<>(SecretState.EXPIRED, s.expiresAt());
        }
        // Only record signed-in user identity if the opener belongs to the secret's own tenant;
        // an ANYONE secret opened by a user signed in to a DIFFERENT tenant is treated as an
        // anonymous external opener so cross-tenant user IDs/handles never leak into this tenant.
        boolean sameTenantUser = opener.user() != null && Objects.equals(opener.user().tenantId(), s.tenantId());
        Long openerId = sameTenantUser ? opener.user().id() : null;
        String openerName = sameTenantUser ? opener.user().username() : null;
        String openerIp = sameTenantUser ? null : opener.ip();
        String openerClient = sameTenantUser ? null : opener.client();
        long updated = repo.markOpened(s.id(), now, openerId, openerName, openerIp, openerClient);
        if (updated == 0) {
            var reloaded = repo.findByPublicId(publicId).orElse(s);
            var st = reloaded.state(now);
            return new Outcome.Gone<>(st, endedAt(reloaded, st));
        }
        var consumed = new SecretShare(s.id(), s.tenantId(), s.publicId(), s.creatorId(), s.label(), null,
                s.verifierHash(), s.audience(), s.createdAt(), s.expiresAt(),
                now, openerId, openerName, openerIp, openerClient, s.revokedAt());
        var creator = users.findById(s.creatorId()).orElse(null);
        if (creator != null) {
            notices.deliver(creator, creator, receiptBody(consumed));
        }
        return new Outcome.Ok<>(new Opened(payload, props.getDisplaySeconds()));
    }

    /**
     * Evaluates verifier match, waiting state, and the secret's own tenant audience policy
     * ({@code settings.publicSecretsAllowed(s.tenantId())}). Enforces same-tenant authentication
     * for {@link SecretAudience#SIGNED_IN} secrets; returns {@code null} when access is permitted.
     */
    private @Nullable Outcome<?> guard(Optional<SecretShare> share, @Nullable String verifier,
                                       @Nullable Long viewerTenantId, Instant now) {
        var candidate = SecretCodec.verifierHashOrNull(verifier);
        if (share.isEmpty() || !share.get().verifierMatches(candidate)) {
            return new Outcome.NotFound<>();
        }
        var s = share.get();
        var state = s.state(now);
        if (state != SecretState.WAITING) {
            return new Outcome.Gone<>(state, endedAt(s, state));
        }
        boolean publicAllowed = settings.publicSecretsAllowed(s.tenantId());
        boolean sameTenantSignedIn = viewerTenantId != null && Objects.equals(viewerTenantId, s.tenantId());
        if (!sameTenantSignedIn && s.effectiveAudience(publicAllowed) == SecretAudience.SIGNED_IN) {
            return new Outcome.SignInRequired<>();
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> Outcome<T> cast(Outcome<?> refusal) {
        return (Outcome<T>) refusal;
    }

    private static @Nullable Instant endedAt(SecretShare s, SecretState state) {
        return switch (state) {
            case OPENED -> s.openedAt();
            case REVOKED -> s.revokedAt();
            case EXPIRED -> s.expiresAt();
            case WAITING -> null;
        };
    }

    static String receiptBody(SecretShare s) {
        var what = s.label() == null
                ? "Your secret"
                : "Your secret “" + MarkdownEscape.inline(s.label()) + "”";
        String who;
        if (s.openedAnonymously()) {
            boolean hasClientMeta = (s.openedIp() != null && !s.openedIp().isBlank())
                    || (s.openedClient() != null && !s.openedClient().isBlank());
            who = hasClientMeta
                    ? "someone outside this workspace — their IP address and browser are on Your secrets (/secrets)"
                    : "someone outside this workspace";
        } else {
            who = "@" + s.openedByName();
        }
        return "🔓 " + what + " was opened by " + who + ". The link no longer works.";
    }

    static @Nullable String normaliseLabel(@Nullable String label) {
        if (label == null) return null;
        var s = label.replaceAll("\\s+", " ").strip();
        if (s.isEmpty()) return null;
        if (s.codePointCount(0, s.length()) > MAX_LABEL_CHARS) {
            throw new PublicBadRequestException("A label can be at most " + MAX_LABEL_CHARS + " characters.");
        }
        return s;
    }

    private static String displayName(User u) {
        return u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName();
    }
}
