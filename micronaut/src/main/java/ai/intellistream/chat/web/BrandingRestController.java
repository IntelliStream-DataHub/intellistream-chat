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

import ai.intellistream.chat.domain.Tenant;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import ai.intellistream.chat.security.KeycloakOpenIdAuthenticationMapper;
import ai.intellistream.chat.security.KeycloakOrgClaimsParser;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.security.TenantSummary;
import ai.intellistream.chat.service.AppSettingsService;
import ai.intellistream.chat.service.TenantService;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.http.server.types.files.SystemFile;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Serves per-workspace branding logos ({@code /branding/logo/{tenantSlug}} and legacy
 * {@code /branding/logo}).
 *
 * <p><strong>Proxy-poisoning prevention:</strong> Every response — including {@code 302} fallback
 * redirects, {@code 304}, {@code 403}, {@code 404}, and versioned {@code immutable} logos — sets
 * {@code Cache-Control: private, ...} (never {@code public}) so reverse proxies and shared CDNs
 * never cache one tenant's logo or redirect and serve it across tenant boundaries. The legacy
 * unkeyed {@code /branding/logo} route additionally enforces {@code private, no-store} because its
 * URL does not include the tenant slug.
 */
@Controller
@Secured(SecurityRule.IS_ANONYMOUS)
@ExecuteOn(TaskExecutors.BLOCKING)
public class BrandingRestController {

    private final AppSettingsService settings;
    private final TenantService tenantService;
    private final KeycloakOrgClaimsParser orgClaimsParser;
    private final HttpServerConfiguration serverConfiguration;
    private final Path brandingDir;

    public BrandingRestController(AppSettingsService settings,
                                  TenantService tenantService,
                                  KeycloakOrgClaimsParser orgClaimsParser,
                                  HttpServerConfiguration serverConfiguration,
                                  @Value("${ichat.branding.dir:./data/branding}") String brandingDirPath) {
        this.settings = settings;
        this.tenantService = tenantService;
        this.orgClaimsParser = orgClaimsParser;
        this.serverConfiguration = serverConfiguration;
        this.brandingDir = Path.of(brandingDirPath).toAbsolutePath().normalize();
    }

    /**
     * Serves a tenant-scoped custom logo only to callers authorized for {@code tenantSlug} (active
     * workspace, accessible workspace in their OIDC/JWT memberships, or matching custom-domain
     * {@code Host}). Never emits {@code public} caching so shared proxies cannot cache across
     * tenants.
     */
    @Get("/branding/logo/{tenantSlug}")
    public HttpResponse<?> tenantLogo(@PathVariable String tenantSlug,
                                      @Nullable @QueryValue("v") Long versionParam,
                                      @Nullable Authentication auth,
                                      @Nullable TenantContext tenant,
                                      HttpRequest<?> request) throws IOException {
        Long authorizedTenantId = resolveAuthorizedTenantId(tenantSlug, auth, tenant, request);
        if (authorizedTenantId == null) {
            return HttpResponse.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store");
        }
        return serveLogo(authorizedTenantId, versionParam, request, true);
    }

    @Get("/branding/logo")
    public HttpResponse<?> logo(@Nullable @QueryValue("v") Long versionParam,
                                @Nullable TenantContext tenant,
                                HttpRequest<?> request) throws IOException {
        Long targetTenantId;
        if (tenant != null) {
            targetTenantId = tenant.tenantId();
        } else {
            targetTenantId = CommonViewModelDecorator.resolveTenantByHost(request, serverConfiguration, tenantService)
                    .map(Tenant::id).orElse(null);
        }
        if (targetTenantId == null) {
            return HttpResponse.temporaryRedirect(URI.create("/img/logo.svg"))
                    .status(HttpStatus.FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store");
        }
        return serveLogo(targetTenantId, versionParam, request, false);
    }

    private HttpResponse<?> serveLogo(long tenantId,
                                      @Nullable Long versionParam,
                                      HttpRequest<?> request,
                                      boolean slugKeyed) throws IOException {
        var s = settings.current(tenantId);
        if (!s.hasCustomLogo()) {
            return HttpResponse.temporaryRedirect(URI.create("/img/logo.svg"))
                    .status(HttpStatus.FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, slugKeyed ? "private, no-cache" : "private, no-store");
        }
        var path = AppSettingsService.resolveLogoPath(brandingDir, s.logoPath());
        if (path == null || !Files.isRegularFile(path)) {
            return HttpResponse.notFound()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store");
        }
        var version = s.logoVersion();
        var etag = "\"" + tenantId + "-" + s.logoPath() + "-" + version + "\"";
        String cacheControl;
        if (slugKeyed) {
            // Always "private" (never "public") so shared reverse proxies/CDNs cannot cache one
            // tenant's logo for another caller; browser caching is still allowed on versioned URLs.
            cacheControl = (versionParam != null && version > 0 && versionParam.longValue() == version)
                    ? "private, max-age=31536000, immutable"
                    : "private, max-age=86400";
        } else {
            // Legacy /branding/logo is not tenant-keyed in the URL, so forbid even browser caching.
            cacheControl = "private, no-store";
        }
        if (slugKeyed && UploadParts.etagMatches(request, etag)) {
            return HttpResponse.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl);
        }
        var declared = s.logoContentType() == null ? "" : s.logoContentType().toLowerCase(Locale.ROOT);
        int semi = declared.indexOf(';');
        var bareDeclared = (semi >= 0 ? declared.substring(0, semi) : declared).strip();
        var isSvg = bareDeclared.equals("image/svg+xml");
        var media = UploadParts.parseMediaType(declared);
        var resp = HttpResponse.ok(new SystemFile(path.toFile(), media))
                .contentType(media)
                .header(HttpHeaders.CONTENT_LENGTH, Long.toString(Files.size(path)))
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                .header("X-Content-Type-Options", "nosniff");
        if (isSvg) {
            // Admin uploads reject SVG, but force download if a legacy SVG ever exists on disk
            // so inline scripts cannot execute in the application origin.
            resp.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"logo.svg\"");
        }
        return resp;
    }

    private @Nullable Long resolveAuthorizedTenantId(String tenantSlug,
                                                     @Nullable Authentication auth,
                                                     @Nullable TenantContext tenant,
                                                     HttpRequest<?> request) {
        if (tenantSlug == null || tenantSlug.isBlank()) {
            return null;
        }
        String needle = tenantSlug.trim();
        if (tenant != null) {
            if (tenant.slug().equalsIgnoreCase(needle)) {
                return tenant.tenantId();
            }
            for (TenantSummary available : tenant.availableTenants()) {
                if (available.slug().equalsIgnoreCase(needle)) {
                    return available.tenantId();
                }
            }
        } else if (auth != null && !(auth instanceof ApiKeyAuthentication)) {
            var orgs = KeycloakOpenIdAuthenticationMapper.organizationsOf(auth, orgClaimsParser);
            for (TenantSummary available : tenantService.resolveAvailableTenants(orgs, orgClaimsParser)) {
                if (available.slug().equalsIgnoreCase(needle)) {
                    return available.tenantId();
                }
            }
        }
        var domainTenant = CommonViewModelDecorator.resolveTenantByHost(request, serverConfiguration, tenantService);
        if (domainTenant.isPresent()
                && domainTenant.get().id() != null
                && domainTenant.get().slug().equalsIgnoreCase(needle)) {
            return domainTenant.get().id();
        }
        return null;
    }
}
