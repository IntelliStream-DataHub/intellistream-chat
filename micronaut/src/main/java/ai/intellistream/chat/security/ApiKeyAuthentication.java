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

import io.micronaut.security.authentication.Authentication;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Dedicated {@link Authentication} type minted exclusively by {@link ApiKeyAuthenticationFetcher}
 * (and benchmark auth in {@code bench} env). Bound strictly to a single tenant and user, carrying
 * {@code ROLE_USER} only — never workspace or platform admin privileges.
 *
 * <p>Using a concrete Java type rather than string attributes prevents a misconfigured OIDC/JWT
 * claim mapper from forging internal API-key provenance or targeting another tenant or user id.
 */
public final class ApiKeyAuthentication implements Authentication {

    private static final List<String> ROLES = List.of(KeycloakRolesFinder.ROLE_USER);

    private final long tenantId;
    private final String tenantSlug;
    private final long userId;
    private final String username;
    private final String subject;
    private final @Nullable Instant expiresAt;
    private final Map<String, Object> attributes;

    public ApiKeyAuthentication(long tenantId,
                                String tenantSlug,
                                long userId,
                                String username,
                                String subject) {
        this(tenantId, tenantSlug, userId, username, subject, null);
    }

    public ApiKeyAuthentication(long tenantId,
                                String tenantSlug,
                                long userId,
                                String username,
                                String subject,
                                @Nullable Instant expiresAt) {
        this.tenantId = tenantId;
        this.tenantSlug = Objects.requireNonNull(tenantSlug, "tenantSlug");
        this.userId = userId;
        this.username = Objects.requireNonNull(username, "username");
        this.subject = Objects.requireNonNull(subject, "subject");
        this.expiresAt = expiresAt;
        this.attributes = Map.of(
                "sub", this.subject,
                "preferred_username", this.username,
                "tenant_id", this.tenantId,
                "tenant_slug", this.tenantSlug
        );
    }

    public long getTenantId() {
        return tenantId;
    }

    public String getTenantSlug() {
        return tenantSlug;
    }

    public long getUserId() {
        return userId;
    }

    public String getUsername() {
        return username;
    }

    public String getSubject() {
        return subject;
    }

    /** Optional key expiration timestamp enforced on long-lived WebSocket connections. */
    public @Nullable Instant getExpiresAt() {
        return expiresAt;
    }

    @Override
    public String getName() {
        return username;
    }

    @Override
    public Collection<String> getRoles() {
        return ROLES;
    }

    @Override
    public Map<String, Object> getAttributes() {
        return attributes;
    }
}
