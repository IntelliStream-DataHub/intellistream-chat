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

import ai.intellistream.chat.attachments.AttachmentBytes;
import ai.intellistream.chat.domain.ChannelCreationPolicy;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.i18n.TimeFormats;
import ai.intellistream.chat.moderation.AuditService;
import ai.intellistream.chat.moderation.BanService;
import ai.intellistream.chat.moderation.MessageModerationService;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.dto.ChannelEvent;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Part;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.multipart.CompletedFileUpload;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.session.Session;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.views.ModelAndView;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Per-workspace admin console gated strictly on active-organization admin membership
 * ({@link TenantContext#tenantAdmin()}, derived from the org's Keycloak admin group such as
 * {@code /workspace-admins}) — never a global {@code ROLE_ADMIN} / {@code ichat-admin} realm role
 * and never granted to personal API keys.
 *
 * <p><strong>Tenant isolation invariants:</strong>
 * <ul>
 *   <li>Every lookup and mutation is scoped to {@code tenant.tenantId()} via
 *       {@code findByIdAndTenantId(...)}; cross-tenant IDs return {@code 404}.</li>
 *   <li>Every mutating POST accepts {@code expectedTenant} and runs
 *       {@link #checkExpectedTenant} so a stale {@code /admin} tab opened before a workspace
 *       switch in another tab cannot mutate the newly selected workspace.</li>
 * </ul>
 */
@Controller("/admin")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class AdminController {

    private static final URI ADMIN_URI = URI.create("/admin");
    static final long MAX_LOGO_BYTES = 256 * 1024;
    static final Set<String> ALLOWED_LOGO_TYPES = Set.of("image/png", "image/jpeg", "image/webp");

    public record AuditRow(
            Instant createdAt,
            @Nullable User actor,
            String action,
            @Nullable User targetUser,
            @Nullable String targetRef,
            @Nullable String detail
    ) {}

    private final AppSettingsService settings;
    private final ChannelRepository channels;
    private final UserRepository users;
    private final UserService userService;
    private final ChannelMemberRepository members;
    private final MessageRepository messages;
    private final CurrentUser currentUser;
    private final Path brandingDir;
    private final BanService banService;
    private final MessageModerationService messageModeration;
    private final StorageQuotaService storageQuotas;
    private final AuditService auditService;
    private final ChannelService channelService;
    private final ChannelDestruction channelDestruction;
    private final WsHub wsHub;
    private final ChannelAlertPublisher channelAlerts;
    private final TimeFormats timeFormats;
    private final SynchronousTransactionManager<Connection> txManager;

    public AdminController(AppSettingsService settings,
                           ChannelRepository channels,
                           UserRepository users,
                           UserService userService,
                           ChannelMemberRepository members,
                           MessageRepository messages,
                           CurrentUser currentUser,
                           @Value("${ichat.branding.dir:./data/branding}") String brandingDirPath,
                           BanService banService,
                           MessageModerationService messageModeration,
                           StorageQuotaService storageQuotas,
                           AuditService auditService,
                           ChannelService channelService,
                           ChannelDestruction channelDestruction,
                           WsHub wsHub,
                           ChannelAlertPublisher channelAlerts,
                           TimeFormats timeFormats,
                           SynchronousTransactionManager<Connection> txManager) {
        this.settings = settings;
        this.channels = channels;
        this.users = users;
        this.userService = userService;
        this.members = members;
        this.messages = messages;
        this.currentUser = currentUser;
        this.brandingDir = Path.of(brandingDirPath).toAbsolutePath().normalize();
        this.banService = banService;
        this.messageModeration = messageModeration;
        this.storageQuotas = storageQuotas;
        this.auditService = auditService;
        this.channelService = channelService;
        this.channelDestruction = channelDestruction;
        this.wsHub = wsHub;
        this.channelAlerts = channelAlerts;
        this.timeFormats = timeFormats;
        this.txManager = txManager;
    }

    @Get
    @Produces(MediaType.TEXT_HTML)
    public ModelAndView<Map<String, Object>> index(Authentication auth,
                                                   TenantContext tenant,
                                                   HttpRequest<?> request) {
        requireWorkspaceAdmin(auth, tenant);
        // Resolve the admin BEFORE starting a read-only transaction so first-login provisioning
        // or OIDC claim/zone updates can write to Postgres without hitting READ ONLY mode.
        var me = currentUser.resolve(auth, tenant);
        var model = new HashMap<String, Object>();
        timeFormats.into(model, me, request);
        txManager.executeRead(status -> {
            populateDashboardModel(me, tenant.tenantId(), model);
            return null;
        });
        return new ModelAndView<>("admin", model);
    }

    private void populateDashboardModel(User me, long tenantId, Map<String, Object> model) {
        var s = settings.current(tenantId);

        var memberCounts = new HashMap<Long, Long>();
        for (var r : members.countMembersPerChannel(tenantId)) {
            memberCounts.put(r.id(), r.count());
        }
        var messageCounts = new HashMap<Long, Long>();
        for (var r : messages.countTopLevelLivePerChannel(tenantId)) {
            messageCounts.put(r.id(), r.count());
        }

        var channelRows = new ArrayList<Map<String, Object>>();
        for (var c : channels.findByTenantIdOrderByNameAsc(tenantId)) {
            var row = new HashMap<String, Object>();
            row.put("id", c.id());
            row.put("name", c.name());
            row.put("type", c.type().name());
            row.put("memberCount", memberCounts.getOrDefault(c.id(), 0L));
            row.put("messageCount", messageCounts.getOrDefault(c.id(), 0L));
            row.put("createdAt", c.createdAt());
            row.put("archived", c.isArchived());
            row.put("archivedAt", c.archivedAt());
            row.put("archivedBy", c.archivedByUsername());
            channelRows.add(row);
        }

        boolean exposeEmails = s.exposeUserEmails();
        var allUsers = new ArrayList<>(users.findByTenantIdOrderByCreatedAtAsc(tenantId));
        var usageByUser = storageQuotas.usageForAll(tenantId, allUsers);
        var userRows = new ArrayList<Map<String, Object>>(allUsers.size());
        for (var u : allUsers) {
            var row = new HashMap<String, Object>();
            row.put("id", u.id());
            row.put("username", u.username());
            row.put("displayName", u.displayName());
            row.put("email", exposeEmails ? u.email() : maskEmail(u.email()));
            row.put("createdAt", u.createdAt());
            row.put("lastActiveAt", u.lastActiveAt());
            row.put("admin", u.admin());
            row.put("suspended", u.isSuspended());
            row.put("suspendedAt", u.suspendedAt());
            row.put("suspensionNote", u.suspensionNote());
            var usage = usageByUser.get(u.id());
            row.put("bytesUsed", usage != null ? usage.bytesUsed() : 0L);
            row.put("quotaBytes", usage != null ? usage.quotaBytes() : null);
            row.put("effectiveQuotaBytes", usage != null ? usage.effectiveQuotaBytes() : storageQuotas.defaultQuotaBytes());
            row.put("percentUsed", usage != null ? usage.percentUsed() : 0);
            userRows.add(row);
        }

        var rawAudits = auditService.recent(tenantId, 50, 0);
        var auditUserIds = new HashSet<Long>();
        for (var a : rawAudits) {
            if (a.actorId() != null) auditUserIds.add(a.actorId());
            if (a.targetUser() != null) auditUserIds.add(a.targetUser());
        }
        var auditUsers = userService.findByIdMapInTenant(tenantId, auditUserIds);
        var auditRows = rawAudits.stream()
                .map(a -> new AuditRow(
                        a.createdAt(),
                        a.actorId() == null ? null : auditUsers.get(a.actorId()),
                        a.action(),
                        a.targetUser() == null ? null : auditUsers.get(a.targetUser()),
                        a.targetRef(),
                        a.detail()))
                .toList();

        model.put("me", me);
        model.put("settings", s);
        model.put("channelRows", channelRows);
        model.put("userRows", userRows);
        model.put("channelCreation", s.channelCreation().name());
        model.put("totalStorageBytes", storageQuotas.totalBytesUsed(tenantId));
        model.put("defaultQuotaBytes", storageQuotas.defaultQuotaBytes());
        model.put("auditRows", auditRows);
    }

    @Post("/title")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> updateTitle(@Nullable String title,
                                       @Nullable String expectedTenant,
                                       Authentication auth,
                                       TenantContext tenant,
                                       HttpRequest<?> request,
                                       @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        try {
            settings.updateTitle(tenant.tenantId(), title == null ? "" : title);
            flash(session, "Title updated.");
        } catch (IllegalArgumentException | PublicBadRequestException ex) {
            error(session, ex.getMessage());
        }
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/logo")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public HttpResponse<?> uploadLogo(@Part("logo") @Nullable CompletedFileUpload file,
                                      @Part("expectedTenant") @Nullable String expectedTenant,
                                      Authentication auth,
                                      TenantContext tenant,
                                      HttpRequest<?> request,
                                      @Nullable Session session) throws IOException {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) {
            if (file != null) {
                try { file.close(); } catch (Exception ignored) {}
            }
            return conflict;
        }
        if (file == null) {
            error(session, "Pick a file to upload.");
            return HttpResponse.seeOther(ADMIN_URI);
        }
        try (file) {
            if (file.getSize() <= 0) {
                error(session, "Pick a file to upload.");
                return HttpResponse.seeOther(ADMIN_URI);
            }
            if (file.getSize() > MAX_LOGO_BYTES) {
                error(session, "Logo too large (max " + (MAX_LOGO_BYTES / 1024) + " KB).");
                return HttpResponse.seeOther(ADMIN_URI);
            }
            String declaredType = file.getContentType().map(MediaType::getName).orElse("");
            if (declaredType.isBlank() || !ALLOWED_LOGO_TYPES.contains(declaredType.toLowerCase(Locale.ROOT))) {
                error(session, "Unsupported file type. Use PNG, JPG, or WebP.");
                return HttpResponse.seeOther(ADMIN_URI);
            }
            long tid = tenant.tenantId();
            Path tenantDir = brandingDir.resolve(Long.toString(tid)).normalize();
            if (!tenantDir.startsWith(brandingDir)) {
                throw new IllegalStateException("Tenant branding path escaped root");
            }
            Files.createDirectories(tenantDir);
            storageQuotas.requireHeadroom(tenantDir);
            Path dest = null;
            String sniffedType;
            try (var in = new java.io.BufferedInputStream(file.getInputStream())) {
                // Pure magic-byte detection (no filename extension fallback) so non-image bytes
                // disguised as logo.png are always rejected.
                sniffedType = AttachmentBytes.sniffContentType(in, "", null);
                if (sniffedType == null || !ALLOWED_LOGO_TYPES.contains(sniffedType.toLowerCase(Locale.ROOT))) {
                    error(session, "Unsupported file type. Use PNG, JPG, or WebP.");
                    return HttpResponse.seeOther(ADMIN_URI);
                }
                String ext = pickExtension(sniffedType);
                String filename = "logo-" + UUID.randomUUID() + "." + ext;
                String relativePath = AppSettingsService.tenantLogoRelativePath(tid, filename);
                dest = AppSettingsService.resolveLogoPath(brandingDir, relativePath);
                if (dest == null) {
                    throw new IllegalStateException("Logo path escaped branding root");
                }
                AttachmentBytes.streamToFile(in, dest, MAX_LOGO_BYTES);
                var change = settings.setLogoReturningPrevious(tid, relativePath, sniffedType);
                deleteContainedLogo(change.previousLogoPath());
            } catch (RuntimeException | IOException ex) {
                if (dest != null) {
                    try { Files.deleteIfExists(dest); } catch (IOException ignored) {}
                }
                throw ex;
            }
            flash(session, "Logo updated.");
            return HttpResponse.seeOther(ADMIN_URI);
        }
    }

    @Post("/logo/clear")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> clearLogo(@Nullable String expectedTenant,
                                     Authentication auth,
                                     TenantContext tenant,
                                     HttpRequest<?> request,
                                     @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var change = settings.clearLogoReturningPrevious(tenant.tenantId());
        deleteContainedLogo(change.previousLogoPath());
        flash(session, "Logo reset to default.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    private void deleteContainedLogo(@Nullable String previousLogoPath) {
        Path target = AppSettingsService.resolveLogoPath(brandingDir, previousLogoPath);
        if (target == null) return;
        try { Files.deleteIfExists(target); } catch (IOException ignored) {}
    }

    @Post("/email-visibility")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> setEmailVisibility(@Nullable String expose,
                                              @Nullable String expectedTenant,
                                              Authentication auth,
                                              TenantContext tenant,
                                              HttpRequest<?> request,
                                              @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        boolean enable = "true".equalsIgnoreCase(expose) || "on".equalsIgnoreCase(expose);
        settings.setExposeUserEmails(tenant.tenantId(), enable);
        flash(session, enable
                ? "User emails are now visible on the admin page."
                : "User emails are now masked on the admin page.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/public-secrets")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> setPublicSecrets(@Nullable String allow,
                                            @Nullable String expectedTenant,
                                            Authentication auth,
                                            TenantContext tenant,
                                            HttpRequest<?> request,
                                            @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        boolean enable = "true".equalsIgnoreCase(allow) || "on".equalsIgnoreCase(allow);
        settings.setAllowPublicSecrets(tenant.tenantId(), enable);
        flash(session, enable
                ? "One-time secrets can now be opened by people without an account, when their creator allows it."
                : "One-time secrets now always require sign-in to open.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/channel-creation")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> setChannelCreation(@Nullable String policy,
                                              @Nullable String expectedTenant,
                                              Authentication auth,
                                              TenantContext tenant,
                                              HttpRequest<?> request,
                                              @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var applied = settings.setChannelCreationPolicy(tenant.tenantId(), ChannelCreationPolicy.parse(policy));
        flash(session, applied == ChannelCreationPolicy.ADMINS_ONLY
                ? "Only administrators can create channels now."
                : "Everyone can create channels now.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/channels/{id}/unarchive")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> unarchiveChannel(@PathVariable Long id,
                                            @Nullable String expectedTenant,
                                            Authentication auth,
                                            TenantContext tenant,
                                            HttpRequest<?> request,
                                            @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var channel = channels.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such channel: " + id));
        var live = channelService.unarchive(channel, me, CurrentUser.isWorkspaceAdmin(auth, tenant));
        var event = ChannelEvent.unarchived(live);
        wsHub.broadcast("/topic/channels/" + live.id(), event);
        channelAlerts.alertChannelEvent(tenant.tenantId(), live.id(), event);
        flash(session, "#" + live.name() + " is no longer archived.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/channels/{id}/delete")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> deleteChannel(@PathVariable Long id,
                                         @Nullable String name,
                                         @Nullable String expectedTenant,
                                         Authentication auth,
                                         TenantContext tenant,
                                         HttpRequest<?> request,
                                         @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var channel = channels.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such channel: " + id));
        String chName = channel.name();
        try {
            channelDestruction.destroy(channel, me, CurrentUser.isWorkspaceAdmin(auth, tenant), name);
        } catch (PublicBadRequestException e) {
            error(session, "#" + chName + " was not deleted: " + e.getMessage());
            return HttpResponse.seeOther(ADMIN_URI);
        }
        flash(session, "#" + chName + " deleted, with everything in it.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/users/{id}/suspend")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> suspendUser(@PathVariable Long id,
                                       @Nullable String note,
                                       @Nullable String expectedTenant,
                                       Authentication auth,
                                       TenantContext tenant,
                                       HttpRequest<?> request,
                                       @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var target = users.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such user: " + id));
        flash(session, banService.suspend(me, target, note).summary());
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/users/{id}/unsuspend")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> unsuspendUser(@PathVariable Long id,
                                         @Nullable String expectedTenant,
                                         Authentication auth,
                                         TenantContext tenant,
                                         HttpRequest<?> request,
                                         @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var target = users.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such user: " + id));
        flash(session, banService.unsuspend(me, target).summary());
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/users/{id}/revoke-credentials")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> revokeUserCredentials(@PathVariable Long id,
                                                 @Nullable String note,
                                                 @Nullable String expectedTenant,
                                                 Authentication auth,
                                                 TenantContext tenant,
                                                 HttpRequest<?> request,
                                                 @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var target = users.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such user: " + id));
        flash(session, banService.revokeCredentials(me, target, note).summary());
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/users/{id}/messages/purge")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> purgeUserMessages(@PathVariable Long id,
                                             @Nullable String expectedTenant,
                                             Authentication auth,
                                             TenantContext tenant,
                                             HttpRequest<?> request,
                                             @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var target = users.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such user: " + id));
        int removed = messageModeration.deleteAllByAuthor(me, target);
        flash(session, removed + " message(s) removed from " + target.username()
                + ". Reversible until the retention window expires.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/users/{id}/messages/restore")
    @Consumes(MediaType.ALL)
    public HttpResponse<?> restoreUserMessages(@PathVariable Long id,
                                               @Nullable String expectedTenant,
                                               Authentication auth,
                                               TenantContext tenant,
                                               HttpRequest<?> request,
                                               @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var target = users.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such user: " + id));
        int restored = messageModeration.restoreAllByAuthor(me, target);
        flash(session, restored + " message(s) restored for " + target.username() + ".");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    @Post("/users/{id}/quota")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public HttpResponse<?> setQuota(@PathVariable Long id,
                                    @Nullable String quotaMb,
                                    @Nullable String expectedTenant,
                                    Authentication auth,
                                    TenantContext tenant,
                                    HttpRequest<?> request,
                                    @Nullable Session session) {
        requireWorkspaceAdmin(auth, tenant);
        var conflict = checkExpectedTenant(expectedTenant, tenant, request, session);
        if (conflict != null) return conflict;
        var me = currentUser.resolve(auth, tenant);
        var target = users.findByIdAndTenantId(id, tenant.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("No such user: " + id));
        Long bytes = null;
        if (quotaMb != null && !quotaMb.isBlank()) {
            try {
                long mb = Long.parseLong(quotaMb.trim());
                if (mb < 0) {
                    error(session, "Quota must be a non-negative whole number of megabytes.");
                    return HttpResponse.seeOther(ADMIN_URI);
                }
                bytes = Math.multiplyExact(mb, 1024L * 1024L);
            } catch (NumberFormatException | ArithmeticException e) {
                error(session, "Quota must be a valid non-negative whole number of megabytes.");
                return HttpResponse.seeOther(ADMIN_URI);
            }
        }
        storageQuotas.setQuota(me, target, bytes);
        flash(session, bytes == null
                ? "Quota for " + target.username() + " reset to the workspace default."
                : "Quota for " + target.username() + " set to " + (bytes / 1024 / 1024) + " MB.");
        return HttpResponse.seeOther(ADMIN_URI);
    }

    /**
     * Defense-in-depth workspace-admin check: {@code TenantResolutionFilter} gates {@code /admin}
     * before dispatch, and this guard guarantees no global {@code ROLE_ADMIN} realm role or
     * personal API key can invoke an admin handler even if called directly.
     */
    private static void requireWorkspaceAdmin(Authentication auth, @Nullable TenantContext tenant) {
        if (tenant == null || !tenant.tenantAdmin() || auth instanceof ApiKeyAuthentication) {
            throw new AccessDeniedException("Workspace admin access required.");
        }
    }

    /**
     * Stale-tab guard for mutating {@code /admin} POSTs: compares the form's hidden
     * {@code expectedTenant} slug against the session's current active {@link TenantContext}.
     * Browser form submissions flash an error and redirect {@code 303 /admin} (never applying
     * changes to the wrong workspace); non-HTML callers receive {@code 409 tenant_switched}.
     */
    private static @Nullable HttpResponse<?> checkExpectedTenant(@Nullable String expectedTenant,
                                                                 TenantContext tenant,
                                                                 HttpRequest<?> request,
                                                                 @Nullable Session session) {
        if (expectedTenant == null || expectedTenant.isBlank()) {
            return null;
        }
        if (expectedTenant.trim().equalsIgnoreCase(tenant.slug())) {
            return null;
        }
        boolean acceptsHtml = request.getHeaders().accept().stream()
                .anyMatch(mt -> MediaType.TEXT_HTML.equalsIgnoreCase(mt.getName()));
        if (acceptsHtml && session != null) {
            error(session, "Your active workspace changed to '" + tenant.name()
                    + "' (" + tenant.slug() + "). No changes were applied; review this workspace and try again.");
            return HttpResponse.seeOther(ADMIN_URI)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        return HttpResponse.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .body(Map.of(
                        "code", "tenant_switched",
                        "activeTenant", tenant.slug(),
                        "error", "Active workspace changed to '" + tenant.slug() + "'; please reload."));
    }

    private static void flash(@Nullable Session session, String msg) {
        if (session != null) {
            session.put(CommonViewModelDecorator.SESSION_FLASH_KEY, msg);
        }
    }

    private static void error(@Nullable Session session, String msg) {
        if (session != null) {
            session.put(CommonViewModelDecorator.SESSION_ERROR_KEY, msg);
        }
    }

    public static String maskEmail(@Nullable String email) {
        if (email == null || email.isBlank()) return "—";
        int at = email.indexOf('@');
        if (at <= 0) return "—";
        String local = email.substring(0, at);
        String domain = email.substring(at);
        int keep = Math.min(2, local.length());
        return local.substring(0, keep) + "…" + domain;
    }

    private static String pickExtension(String contentType) {
        return switch (contentType.toLowerCase(Locale.ROOT)) {
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            case "image/webp" -> "webp";
            default -> "bin";
        };
    }
}
