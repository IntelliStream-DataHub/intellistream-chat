# Upgrading from Spring Boot 4 to Micronaut 5

IntelliStream Chat's Micronaut 5 module (`:micronaut`) is an **in-place replacement** for the
Spring Boot 4 JAR on an existing deployment. The multi-tenant Micronaut release adds Flyway
migration `V22__multi_tenant.sql` (bundled in `micronaut/src/main/resources/db/migration/`) to
introduce single-realm Keycloak Organizations multi-tenancy and automatically backfill existing
single-tenant data into a default workspace.

> **Important — V22 schema upgrade & rollback:** Because `V22__multi_tenant.sql` alters existing
> tables (adding `tenants`, per-tenant `users`, `tenant_id` columns, and composite foreign keys),
> **rolling back to a pre-V22 Spring Boot build is no longer a zero-migration JAR swap — it
> requires restoring your pre-upgrade `pg_dump` backup.** Always take a verified `pg_dump`
> immediately before starting the multi-tenant Micronaut JAR for the first time.

## What stays identical (and what V22 upgrades)

- **PostgreSQL schema & Flyway history (PostgreSQL 16+, 19 recommended):** `:micronaut` runs the shared
  `src/main/resources/db/migration/V1__init.sql` through `V21__...` migrations against the same
  `flyway_schema_history` table, followed by `micronaut/src/main/resources/db/migration/V22__multi_tenant.sql`.
  *(Upgrading PostgreSQL itself is not required for `V22`. If you also upgrade an existing
  Docker/Podman Compose volume from `postgres:18-alpine` to `postgres:19-alpine`, `PGDATA` moves
  from `/var/lib/postgresql/18/docker` to `/var/lib/postgresql/19/docker`: PG 19 starts an empty
  cluster while the PG 18 data remains under `18/docker` — dump/restore or run `pg_upgrade` to keep
  existing data, or `podman compose down -v` to discard local dev state.)*
  `V22` creates the `tenants` table (seeding default tenant `id=1`, `keycloak_org_id='default'`,
  `slug='default'`), converts `app_settings` from singleton `id=1` to per-tenant `tenant_id`, and
  backfills all existing single-tenant rows into tenant `1` using PostgreSQL 11+ metadata-only
  `NOT NULL DEFAULT 1` + `DROP DEFAULT` (avoiding full-table rewrites; plan a brief maintenance
  window on multi-million-row installs for composite FK validation and index builds).
- **Data directories:** Attachments (`ICHAT_ATTACHMENTS_DIR`), avatars (`ICHAT_AVATARS_DIR`),
  branding logos (`ICHAT_BRANDING_DIR`), link preview thumbnails (`ICHAT_LINK_PREVIEWS_DIR`), and
  the embedded Lucene full-text search index (`ICHAT_SEARCH_LUCENE_DIR`) keep the same root paths.
  Existing flat V21 files continue to be read seamlessly; new multi-tenant files are stored under
  `{dir}/{tenantId}/...`, and Lucene automatically rebuilds on first boot (`SCHEMA_VERSION` 3 → 4)
  to index `tenant_id`.
- **Environment variables:** Existing `SERVER_*`, `ICHAT_*`, and `KEYCLOAK_*` environment
  variables continue to work — with the exceptions noted under
  [Notable operational differences](#notable-operational-differences) below (in particular,
  `ICHAT_IDENTITY_LINK_BY_VERIFIED_EMAIL` now defaults to `false`, and
  `ICHAT_MODERATION_KEYCLOAK_WRITETHROUGH_ENABLED=true` fails startup fast) — including:
  - Database & optional read replica (`ICHAT_DB_URL`, `ICHAT_DB_USERNAME`, `ICHAT_DB_PASSWORD`, `ICHAT_DB_POOL_SIZE`, `ICHAT_DB_REPLICA_*`)
  - Optional Vault / OpenBao KV-v2 backend (`ICHAT_VAULT_*`, token or AppRole + `-file` credentials, all 23 recognised KV-v2 keys)
  - Keycloak OIDC (`KEYCLOAK_ISSUER_URI`, `KEYCLOAK_CLIENT_ID`, `KEYCLOAK_CLIENT_SECRET`, `ICHAT_JWT_ACCEPTED_CLIENTS`)
  - Multi-tenancy (`ICHAT_DEFAULT_ORG_ID`, `ICHAT_ORG_ADMIN_GROUP`, `ICHAT_OIDC_ORG_REFRESH_INTERVAL` — see [Keycloak Organizations setup](#configuring-keycloak-268-organizations--organization-groups) below)
  - SMTP email notifications (`ICHAT_MAIL_*`), WebRTC calls (`ICHAT_CALLS_*`, `ICHAT_TURN_*`), secrets (`ICHAT_SECRETS_*`), moderation/retention (`ICHAT_RETENTION_*`, `ICHAT_PURGE_*`), cleanup (`ICHAT_CLEANUP_*`), MCP (`ICHAT_MCP_ENABLED`), and API docs (`ICHAT_API_DOCS_ENABLED`)
- **Keycloak client URLs:** Same redirect URI (`/login/oauth2/code/keycloak`), same login URL (`/login` / `/oauth2/authorization/keycloak`), same RP-initiated logout (`POST /logout`), same registration link (`/oauth2/authorization/keycloak?action=register`). Multi-tenancy uses a **single realm** with Keycloak 26.8+ Organizations and Organization Groups (configured below).
- **Reverse proxy (nginx / HAProxy):** Same HTTP + WebSocket (`/ws`) proxy config and `X-Forwarded-Proto` / `X-Forwarded-Host` / `X-Forwarded-Port` headers. Trusted proxy peers are controlled by `ICHAT_PROXY_TRUSTED_CIDRS` (`ichat.proxy.trusted-cidrs`, defaulting to loopback, RFC 1918, link-local, CGNAT, and IPv6 ULA; narrow to your exact proxy CIDR(s) or set `none` to disable). `X-Forwarded-{Proto,Host,Port}` use the **rightmost** hop across all header lines (so in multi-proxy chains the final trusted hop must overwrite/forward client-facing scheme, host, and port), and `X-Forwarded-For` is walked right-to-left past trusted proxies.

## Configuring Keycloak 26.8+ Organizations & Organization Groups

The multi-tenant Micronaut runtime uses **Keycloak 26.8+ Organizations and Organization Groups** in
a single realm (`ichat-realm`). Users with zero organization memberships fail closed
(`/no-workspace` in browsers, `403 no_organization` on `/api/**` and `/mcp`), and workspace
`/admin` access is granted **exclusively** by membership in that organization's admin group (the
legacy realm-wide `ichat-admin` role is ignored by Micronaut so an admin in one customer workspace
can never administer another).

Before cutting over an existing realm (or when building a new production realm by hand):

1. **Upgrade Keycloak to 26.8+ (26.8.4+ recommended):**
   Organization Groups and the built-in `oidc-organization-group-membership-mapper` require
   **Keycloak 26.8.0 or later** (**26.8.4+** recommended for December 2026 OIDC/Admin security fixes).
   Upgrade your existing Keycloak server to 26.8+ (ideally 26.8.4+) before continuing.
2. **Enable Organizations on the realm:**
   In Keycloak Admin Console → `ichat-realm` → **Realm settings → General → Organizations** → **ON** → **Save**.
3. **Configure both OIDC mappers on the `organization` client scope:**
   Open **Client scopes → `organization` → Mappers** and ensure both built-in mappers are present
   and emit into ID, access, and userinfo tokens:
   - **`oidc-organization-membership-mapper`** (*Organization Membership*):
     - Claim name: `organization`
     - Claim JSON Type: `JSON` (`jsonType.label=JSON`)
     - Multivalued: **ON** (`multivalued=true`)
     - **Add organization ID: ON (`addOrganizationId=true`)** — required so Micronaut keys tenants
       on immutable Keycloak organization UUIDs rather than mutable aliases.
     - Add to ID token / access token / userinfo / introspection: **ON**
   - **`oidc-organization-group-membership-mapper`** (*Organization Group Membership*):
     - Add to ID token / access token / userinfo / introspection: **ON**
     - (Requires `oidc-organization-membership-mapper` in the same scope; emits
       `"groups": ["/workspace-admins", ...]` inside `organization.<alias>`.)
4. **Attach `organization` as an optional client scope on `ichat-client` and request `scope=organization:*`:**
   - In Keycloak: **Clients → `ichat-client` → Client scopes** → ensure `organization` is attached
     as an **Optional** client scope.
   - Micronaut's `application.yml` already requests `openid`, `profile`, `email`, and
     `organization:*` automatically on OIDC login.
   - **Important:** Do **not** change the scope to bare `organization` — Keycloak's bare
     `organization` scope only emits the claim for single-org users and returns an empty claim for
     users belonging to 2+ organizations. Programmatic Bearer JWT clients should likewise request
     `scope=organization:*` (for multi-org tokens selected via `X-Tenant: <slug>`) or
     `scope=organization:<alias>` (for a single-org token).
5. **Create organizations and the `/workspace-admins` organization group:**
   - Under **Organizations → Create organization**, create an organization for each workspace
     (e.g. Name `Acme Corp`, Alias `acme`, verified email domain if using IdP brokering).
   - Inside each organization's **Groups** tab, create a group named `workspace-admins` (path
     `/workspace-admins`, or match your custom `ICHAT_ORG_ADMIN_GROUP`).
   - Add users as organization members and place workspace administrators in `/workspace-admins`.
6. **Configure Micronaut multi-tenant environment variables:**
   - **`ICHAT_DEFAULT_ORG_ID`** (`ichat.tenancy.default-org-id`, default `default`): **Required
     when migrating an existing single-tenant deployment.** Set this to the Keycloak Organization
     UUID of the organization that should inherit the existing workspace's data (the seeded `id=1`,
     `keycloak_org_id='default'` row created by `V22__multi_tenant.sql`). On the first login for
     that organization, Micronaut atomically relinks tenant `id=1` from `'default'` to that UUID.
     Verify the UUID in Keycloak (**Organizations → `<org>` → URL / API**) **before** starting the
     app for the first time: `TenantService` strictly matches the immutable Keycloak organization
     UUID only (mutable aliases/slugs are never matched, and the unconfigured default `default`
     never auto-relinks an organization aliased `default`). If you omit `ICHAT_DEFAULT_ORG_ID` or
     set it to an alias instead of the UUID, the first login creates a new empty tenant row (`id=2`,
     etc.) leaving users in an empty workspace, and setting the variable afterwards will not relink
     automatically because relinking runs only when no row exists for that `keycloak_org_id`
     (requiring manual database cleanup to fix).
   - **`ICHAT_ORG_ADMIN_GROUP`** (`ichat.security.keycloak.org-admin-group`, default
     `/workspace-admins`): Organization group path whose members receive workspace `/admin` access
     in that tenant.
   - **`ICHAT_OIDC_ORG_REFRESH_INTERVAL`** (`ichat.security.oidc.org-refresh-interval`, default
     `5m`): Interval for back-channel OIDC refresh-token checks on active browser HTTP requests so
     revoked organization memberships or removed `/workspace-admins` rights take effect promptly
     (tearing down WebSockets and revoking personal API keys in any dropped tenant). Note that
     refresh runs on active browser requests — idle WebSocket connections and personal API keys
     (which do not re-check Keycloak org membership per request) are not automatically cut off by
     a Keycloak-only removal alone. For immediate offboarding of regular members, suspend the user
     in `/admin`. For a departing workspace administrator whose stored `users.admin` flag is still
     `true` (because they have not made a subsequent browser/JWT request after leaving
     `/workspace-admins`), `/admin` intentionally refuses direct suspension to prevent mutual admin
     lockout; instead, remove them in Keycloak and click **Revoke credentials**
     (`POST /admin/users/{id}/revoke-credentials`) in `/admin` to immediately revoke all their
     tenant-scoped personal API keys, close their live WebSockets, and force immediate Keycloak
     revalidation on their next request (failing closed on new API-key creation until revalidation
     succeeds). Clearing `users.admin = false` in PostgreSQL is only needed if a demoted admin
     remains in the organization without signing in again and you also want to record a local
     `suspended_at` ban row in `/admin`.

## Notable operational differences

1. **Active browser sessions are invalidated on cutover:** Sessions are stored in memory (cookie name changes from `JSESSIONID` to `SESSION`). Logged-in browser users will transparently re-authenticate via their existing Keycloak SSO session on their next page load.
2. **Real-time WebSocket protocol:** `:micronaut` serves native JSON-over-WebSocket on `/ws` (replacing STOMP frames) and bundles the matching `chat.bundle.min.js` / `conversation.bundle.min.js` automatically. Open browser tabs reconnect after reloading the new versioned assets. If you serve static assets from a CDN or external directory, update them from `scripts/package-release.sh --micronaut <tag>`.
3. **Health endpoint:** `GET /actuator/health` returns `200 OK` (`{"status":"UP"}`) identically for load balancer and systemd health checks.
4. **Java/Spring-specific overrides:** If your `systemd` unit or environment file sets raw `SPRING_*` or `SERVER_TOMCAT_*` overrides instead of `ICHAT_*` / `SERVER_*` / `KEYCLOAK_*` variables, translate them before cutover:
   - `SPRING_DATASOURCE_URL` → `ICHAT_DB_URL`
   - `SPRING_DATASOURCE_USERNAME` → `ICHAT_DB_USERNAME`
   - `SPRING_DATASOURCE_PASSWORD` → `ICHAT_DB_PASSWORD`
   - `SPRING_PROFILES_ACTIVE=dev` → `MICRONAUT_ENVIRONMENTS=dev`
   - `SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES` → `ICHAT_PROXY_TRUSTED_CIDRS` (`ichat.proxy.trusted-cidrs`, backed by `TrustedProxyPolicy`): defaults to loopback, RFC 1918 private, link-local, CGNAT (`100.64.0.0/10`), and IPv6 ULA (`fc00::/7`) (`127.0.0.0/8,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,100.64.0.0/10,::1/128,fe80::/10,fc00::/7`). Narrow to your exact ingress/proxy CIDR(s) in shared VPC/Kubernetes networks (or include a dedicated proxy CIDR if outside those ranges), or set `ICHAT_PROXY_TRUSTED_CIDRS=none` to disable proxy header trust completely; invalid CIDRs are rejected with `IllegalArgumentException`. `X-Forwarded-Proto`, `X-Forwarded-Host`, and `X-Forwarded-Port` use the **rightmost** hop across all header lines to prevent client-injected spoofing, so in multi-proxy chains the final trusted hop must overwrite/forward the client-facing scheme, host, and port; `X-Forwarded-For` is walked right-to-left past trusted proxies.
5. **Verified-email account linking defaults to `false`:** `ICHAT_IDENTITY_LINK_BY_VERIFIED_EMAIL` (`ichat.identity.link-by-verified-email`) now defaults to **`false`** (was `true` in Spring Boot) so recycled corporate email addresses cannot hijack an existing user's history. Enable it strictly as an explicit one-time opt-in during a realm migration and set it back to `false` afterwards. When a same-tenant verified-email relink triggers, Micronaut revokes existing personal API keys, closes live WebSocket sessions, and records a `user.identity.relink` `AdminAudit` entry.
6. **Keycloak moderation write-through removed (fails startup fast):** `ICHAT_MODERATION_KEYCLOAK_WRITETHROUGH_*` is unsupported in multi-tenant Keycloak Organizations mode because disabling a user realm-wide would lock them out of unrelated customer workspaces. Setting `ichat.moderation.keycloak-writethrough.enabled=true` (`ICHAT_MODERATION_KEYCLOAK_WRITETHROUGH_ENABLED=true`) **fails startup fast** with `IllegalStateException`. Remove those variables before starting Micronaut and use tenant-local suspension in `/admin` (or remove the user from their Keycloak organization).

## Build & upgrade steps

1. **Build the runnable Micronaut Shadow JAR:**
   ```bash
   ./gradlew :micronaut:shadowJar
   # Output: micronaut/build/libs/intellistream-chat-micronaut-2.0.0-SNAPSHOT-all.jar
   ```
   Or build a full release tarball (JAR + matching static bundles + checksums):
   ```bash
   ./scripts/package-release.sh --micronaut v2.0.0
   ```
2. **Configure Keycloak Organizations and prepare environment variables:**
   Complete [Configuring Keycloak 26.8+ Organizations & Organization Groups](#configuring-keycloak-268-organizations--organization-groups)
   and note the target organization's Keycloak UUID for `ICHAT_DEFAULT_ORG_ID`.
3. **Stop the Spring Boot service and take a verified, quiesced backup (mandatory before V22):**
   ```bash
   umask 077
   sudo systemctl stop intellistream-chat
   sudo cp /opt/intellistream-chat/intellistream-chat.jar /opt/intellistream-chat/intellistream-chat.jar.pre-micronaut
   sudo -u postgres pg_dump -Fc intellistream_chat > intellistream_chat-pre-micronaut.dump \
     && pg_restore --list intellistream_chat-pre-micronaut.dump >/dev/null
   sudo tar -czf intellistream_chat-data-pre-micronaut.tar.gz /opt/intellistream-chat/data
   ```
   **Do not proceed if `pg_dump` or `pg_restore --list` fails** — a failed dump with shell
   redirection can leave a zero-byte file. Using `umask 077` keeps the backup files unreadable by
   other local users. Stopping the service first ensures no messages, uploads, or deletions land
   after the dump. Keep the saved JAR and both archives until the upgrade is verified — rolling
   back to a pre-V22 Spring Boot build requires restoring them.
4. **Update `/etc/intellistream-chat/env`, replace the JAR, and start Micronaut:**
   Add `ICHAT_DEFAULT_ORG_ID=<keycloak-org-uuid>` (plus `ICHAT_ORG_ADMIN_GROUP` /
   `ICHAT_OIDC_ORG_REFRESH_INTERVAL` if overriding defaults), remove any legacy
   `ICHAT_MODERATION_KEYCLOAK_WRITETHROUGH_*` entries, and apply any proxy/email-linking overrides
   from [Notable operational differences](#notable-operational-differences) (items 4–6) to
   `/etc/intellistream-chat/env`, then:
   ```bash
   sudo cp micronaut/build/libs/intellistream-chat-micronaut-*-all.jar /opt/intellistream-chat/intellistream-chat.jar
   sudo systemctl start intellistream-chat
   ```
5. **Verify health, Flyway `V22`, & logs:**
   ```bash
   curl -fsS http://127.0.0.1:8080/actuator/health
   journalctl -u intellistream-chat -n 50 --no-pager
   ```
6. **Rollback (if needed):** Note that rolling back to the pre-upgrade dump **discards any
   messages, uploads, or changes written after cutover**. Verify the dump first, stop the service,
   rename the V22 database aside (instead of dropping it before the restore succeeds), restore into
   a fresh database through stdin (so `postgres` does not need permission to traverse your home
   directory), restore the data tarball if any attachments or avatars were deleted while Micronaut
   ran, clear the v4 Lucene index, restore the saved Spring Boot JAR, and start it:
   ```bash
   pg_restore --list intellistream_chat-pre-micronaut.dump >/dev/null \
     && sudo systemctl stop intellistream-chat \
     && sudo -u postgres psql -v ON_ERROR_STOP=1 -c "ALTER DATABASE intellistream_chat RENAME TO intellistream_chat_v22;" \
     && sudo -u postgres createdb -O ichat_role intellistream_chat \
     && sudo -u postgres pg_restore --exit-on-error -d intellistream_chat < intellistream_chat-pre-micronaut.dump
   # Restore data/ if any attachments or avatars were deleted during the Micronaut run (safe to skip if none were deleted):
   sudo tar -xzf intellistream_chat-data-pre-micronaut.tar.gz -C /
   sudo find /opt/intellistream-chat/data/lucene -mindepth 1 -delete
   sudo cp /opt/intellistream-chat/intellistream-chat.jar.pre-micronaut /opt/intellistream-chat/intellistream-chat.jar
   sudo systemctl start intellistream-chat
   # Once the restored Spring Boot service is verified healthy, drop the renamed V22 database:
   # sudo -u postgres dropdb intellistream_chat_v22
   ```
   Do **not** use `pg_restore --clean --if-exists` against an existing V22 database: `V22` adds the
   `tenants` table and composite foreign keys (`fk_channels_tenant_creator`,
   `fk_messages_tenant_author`, etc.) that the pre-V22 dump does not know to drop, causing
   `DROP TABLE` / `COPY` failures and leaving a partially restored database. Clearing
   `ICHAT_SEARCH_LUCENE_DIR` is likewise recommended because Spring Boot (Lucene `SCHEMA_VERSION` 3)
   only rebuilds automatically when the on-disk stamp is *lower* than 3, and its startup tail
   reconcile only adds/removes IDs rather than reverting post-upgrade edits on existing message IDs.

## Memory & JVM tuning (low-RAM hosts)

Micronaut 5 removes Hibernate ORM and Spring's runtime reflection graph, runs on Netty 4.2 (whose default adaptive allocator uses far less off-heap memory than Netty 4.1's pooled arenas), defaults Lucene's index RAM buffer to 32 MiB (`ICHAT_SEARCH_RAM_BUFFER_MB=32`), keeps idle DB connections low (`ICHAT_DB_MIN_IDLE=2`), and uses direct buffers for zero-copy WebSocket fan-out. On small hosts (512 MiB–1 GiB RAM), these Java 25 flags cut RSS further:

```bash
java \
  --enable-native-access=ALL-UNNAMED \
  -XX:+UseCompactObjectHeaders \
  -XX:MaxRAMPercentage=65 \
  -XX:MaxDirectMemorySize=128m \
  -jar /opt/intellistream-chat/intellistream-chat.jar
```

- `-XX:+UseCompactObjectHeaders` (JEP 519, Java 25): shrinks every heap object header by 4 bytes (~10–20% smaller live heap).
- `-XX:MaxDirectMemorySize=128m`: caps off-heap direct memory used by Netty 4.2's adaptive allocator and WebSocket buffers.
- `ICHAT_SEARCH_RAM_BUFFER_MB`: defaults to `32` (raise to `128`–`256` only if running huge one-off reindex jobs; lower to `16` on very tight boxes).
