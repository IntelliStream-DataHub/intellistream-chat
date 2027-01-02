# Security Policy

IntelliStream Chat is self-hosted chat that handles private messages, credentials, and file uploads,
so we take security reports seriously. Thank you for helping keep it safe.

## Reporting a vulnerability

**Please do not open a public GitHub issue for security vulnerabilities.**

Report privately through one of:

- **GitHub Security Advisories** — the preferred channel: open a draft advisory under the
  repository's **Security → Advisories → Report a vulnerability** tab. This keeps the report
  private until a fix ships.
- **Email** — `security@intellistream.ai` with a subject starting `[IntelliStream Chat security]`.

Please include:

- the affected version / commit,
- a description of the issue and its impact,
- reproduction steps or a proof-of-concept,
- any suggested remediation.

We aim to acknowledge a report within **72 hours** and to agree on a disclosure timeline with
you. We'll credit reporters in the release notes unless you prefer to remain anonymous.

## Supported versions

| Version | Supported |
|---|---|
| 1.0.x | Yes |
| < 1.0 | No |

Security fixes land on `main` and go out in the next 1.0.x patch release. There is no long-term
support branch for older minors yet; when 1.1 ships, this table will say how long 1.0.x keeps
getting fixes. Run a current 1.0.x build.

## Operator responsibilities

Several controls are the deploying operator's responsibility — the defaults are safe for local
development but **must** be changed before exposing an instance:

- **Harden `keycloak/realm.json` dev defaults before exposing an instance.** The bundled realm is
  a local quickstart and intentionally ships permissive defaults that **must** be tightened in
  production:
  - **Rotate the client secret:** `keycloak/realm.json` ships a well-known dev secret. Regenerate
    it in Keycloak and supply the new value via `KEYCLOAK_CLIENT_SECRET` (the app fails fast at
    startup when OAuth2 is enabled and the secret is unset).
  - **Lock down `redirectUris` and `webOrigins`:** Replace the wildcard `http://localhost:8080/*`
    / `http://127.0.0.1:8080/*` redirect URIs with exact HTTPS endpoints
    (`https://<your-host>/login/oauth2/code/keycloak` and `https://<your-host>/`) and set
    `webOrigins` to `https://<your-host>`.
  - **Require email verification & tighten registration:** Set `verifyEmail: true` (with SMTP
    configured in Keycloak) and disable `registrationAllowed` unless you intentionally run open
    self-registration with CAPTCHA and password policies.
  - **Disable ROPC (`directAccessGrantsEnabled: false`):** Turn off Direct Access Grants on
    `ichat-client` in production; interactive logins use Authorization Code flow and programmatic
    clients should use personal API keys or dedicated confidential clients.
  - **Remove the demo users, demo organizations, and bootstrap admin:** `keycloak/realm.json` seeds
    four demo accounts — `alice` (admin in `acme`, member in `globex`), `bob` (member in `acme`),
    `carol` (admin in `globex`), and `outsider` (0 organizations, fail-closed demo) — plus the
    `acme` and `globex` demo organizations. Delete all four demo users, remove the demo
    organizations, and disable or replace the `admin/admin` Keycloak bootstrap account.
- **Terminate TLS in front of the app** and keep it bound to loopback (`SERVER_ADDRESS=127.0.0.1`)
  behind the proxy — see [`frontend.md`](frontend.md). The app trusts `X-Forwarded-*` from its upstream.
- **Set a concrete upload body cap** at the edge (`client_max_body_size`) — workspace admins have
  no application-side upload ceiling.
- **Back up** the database and the `data/` directory (attachments, avatars, Lucene index).

## Multi-tenant security boundaries (`:micronaut`)

When running the multi-tenant Micronaut runtime (`:micronaut`), tenant isolation is enforced across
authentication, HTTP/WebSocket routing, database foreign keys, search, caching, and moderation:

- **Single-realm Keycloak Organizations & Organization Groups:** Workspace membership and
  workspace administrator rights are derived exclusively from Keycloak 26.8+ `organization` claims
  (`oidc-organization-membership-mapper` with `addOrganizationId=true` plus
  `oidc-organization-group-membership-mapper`, requested via `scope=organization:*`).
  - Authenticated principals belonging to zero enabled organizations **fail closed** (`303
    /no-workspace` in browsers, `403 no_organization` on `/api/**`, `/mcp`, and `/ws` HTTP
    upgrades, with WebSocket close `1008` as an endpoint backstop).
  - `/admin` access requires membership in the active organization's admin group
    (`ICHAT_ORG_ADMIN_GROUP`, default `/workspace-admins`). Realm-wide `ichat-admin` does **not**
    grant cross-tenant `/admin` access in Micronaut.
  - Browser sessions periodically refresh organization claims via back-channel OIDC refresh on
    active HTTP requests (`ICHAT_OIDC_ORG_REFRESH_INTERVAL`, default `5m`), automatically demoting
    removed admins and tearing down WebSocket sessions and personal API keys in any dropped
    workspace. Because refresh runs on active browser requests — and personal API keys do not
    re-check Keycloak organization membership per request — an idle WebSocket or API-key-only
    client is not cut off within that interval by a Keycloak-only removal. For immediate
    offboarding of regular members, **suspend the user in `/admin`**. For a departing workspace
    administrator whose stored `users.admin` flag is still `true` (because they have not made a
    subsequent browser or JWT request after leaving `/workspace-admins`), `/admin` intentionally
    refuses direct suspension to prevent mutual admin lockout; instead, remove them in Keycloak and
    use **Revoke credentials** (`POST /admin/users/{id}/revoke-credentials`) in `/admin`, which
    immediately revokes their tenant-scoped personal API keys, closes live WebSockets, and forces
    immediate Keycloak OIDC revalidation on their next request (failing closed on new personal
    API-key creation until revalidation succeeds). If a demoted admin remains in the Keycloak
    organization without signing in again and you also want to place a local `suspended_at` ban row
    on their dormant account, clear `users.admin = false` in PostgreSQL before suspending them in
    `/admin`.
- **Per-tenant personal API keys:** Personal API keys (`ichat_...`) are bound to a single
  `(tenant_id, user_id)` at creation, never carry admin privileges, and reject any conflicting
  `X-Tenant` header with `403 tenant_mismatch`.
- **Stale-tab protection (`409 tenant_switched`):** Browser API calls and uploads attach
  `X-Tenant` matching the workspace rendered in that tab. If another tab switches the session's
  active workspace (`POST /workspaces/switch`), requests from the stale tab are rejected with
  `409 Conflict` (`{"code":"tenant_switched"}`) rather than mutating the newly selected workspace,
  and admin POST forms similarly validate `expectedTenant`.
- **Per-tenant branding & cache safety:** Custom workspace logos are stored under
  `{brandingDir}/{tenantId}/` and served at `/branding/logo/{slug}` with `Cache-Control: private`
  (never `public`) so reverse proxies and shared CDNs cannot serve one tenant's logo to another.
- **Tenant-local user suspension:** Suspending a user in `/admin` marks only that tenant's
  `users` row (`suspended_at`), disconnects that tenant's WebSocket sessions (`1008`), and revokes
  that tenant's API keys — without disabling the user's realm-wide Keycloak account or affecting
  their access to unrelated customer workspaces.
- **Defense-in-depth data & real-time partitioning:** Composite `(tenant_id, <fk>)` foreign keys
  on core and child tables (`users`, `channels`, `channel_members`, `messages`, `conversations`,
  `api_keys`, etc.) enforce same-tenant ownership in PostgreSQL (leaf join tables such as
  `message_reactions` and `poll_votes` inherit isolation through their tenant-scoped parent rows
  and service guards); Lucene enforces an unconditional `tenant_id` `FILTER` clause on every
  query; `ChannelService` checks `tenant_id` before the `PUBLIC` channel read short-circuit; and
  `WsHub` partitions presence broadcasts by `tenantId` and routes alerts, calls, and subscription
  revocations by tenant-scoped `userId`.

See `README.md`, `QUICKSTART-MANUAL.md`, and `UPGRADING-MICRONAUT.md` for the full production
checklist.
