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

import io.micronaut.serde.annotation.Serdeable;

import java.util.List;
import java.util.Objects;

/**
 * Immutable active-tenant context resolved per HTTP request or WebSocket connection and attached
 * to {@link #REQUEST_ATTR}. Never relies on mutable {@link ThreadLocal} state across Netty event
 * loop / virtual-thread boundaries.
 */
@Serdeable
public record TenantContext(
        long tenantId,
        String slug,
        String keycloakOrgId,
        String name,
        boolean tenantAdmin,
        List<TenantSummary> availableTenants
) {

    public static final String REQUEST_ATTR = "ichat.tenant";

    public TenantContext {
        Objects.requireNonNull(slug, "slug");
        Objects.requireNonNull(keycloakOrgId, "keycloakOrgId");
        Objects.requireNonNull(name, "name");
        availableTenants = availableTenants == null ? List.of() : List.copyOf(availableTenants);
    }

    public boolean hasMultipleTenants() {
        return availableTenants.size() > 1;
    }

    public TenantSummary toSummary() {
        return new TenantSummary(tenantId, slug, keycloakOrgId, name, tenantAdmin);
    }
}
