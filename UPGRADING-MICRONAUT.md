# Upgrading from Spring Boot 4 to Micronaut 5

IntelliStream Chat's Micronaut 5 module (`:micronaut`) is designed as an **in-place, zero-migration replacement** for the Spring Boot 4 JAR on an existing deployment.

## What stays identical (no changes required)

- **PostgreSQL 18 schema & Flyway history:** `:micronaut` runs the exact same `src/main/resources/db/migration/V1__init.sql` through `V21__...` migrations against the same `flyway_schema_history` table. Existing databases upgrade cleanly with zero manual SQL.
- **Data directories:** Attachments (`ICHAT_ATTACHMENTS_DIR`), avatars (`ICHAT_AVATARS_DIR`), branding logos (`ICHAT_BRANDING_DIR`), link preview thumbnails (`ICHAT_LINK_PREVIEWS_DIR`), and the embedded Lucene full-text search index (`ICHAT_SEARCH_LUCENE_DIR`) use identical on-disk layouts and format versions.
- **Environment variables:** All `SERVER_*`, `ICHAT_*`, and `KEYCLOAK_*` environment variables work identically, including:
  - Database & optional read replica (`ICHAT_DB_URL`, `ICHAT_DB_USERNAME`, `ICHAT_DB_PASSWORD`, `ICHAT_DB_POOL_SIZE`, `ICHAT_DB_REPLICA_*`)
  - Optional Vault / OpenBao KV-v2 backend (`ICHAT_VAULT_*`, token or AppRole + `-file` credentials, all 23 recognised KV-v2 keys)
  - Keycloak OIDC (`KEYCLOAK_ISSUER_URI`, `KEYCLOAK_CLIENT_ID`, `KEYCLOAK_CLIENT_SECRET`, `ICHAT_JWT_ACCEPTED_CLIENTS`)
  - SMTP email notifications (`ICHAT_MAIL_*`), WebRTC calls (`ICHAT_CALLS_*`, `ICHAT_TURN_*`), secrets (`ICHAT_SECRETS_*`), moderation/retention (`ICHAT_RETENTION_*`, `ICHAT_PURGE_*`), cleanup (`ICHAT_CLEANUP_*`), MCP (`ICHAT_MCP_ENABLED`), and API docs (`ICHAT_API_DOCS_ENABLED`)
- **Keycloak client configuration:** Same redirect URI (`/login/oauth2/code/keycloak`), same login URL (`/login` / `/oauth2/authorization/keycloak`), same RP-initiated logout (`POST /logout`), same registration link (`/oauth2/authorization/keycloak?action=register`).
- **Reverse proxy (nginx / HAProxy):** Same HTTP + WebSocket (`/ws`) proxy config and `X-Forwarded-Proto` / `X-Forwarded-Host` / `X-Forwarded-Port` headers. Only trusted local/private proxies are honoured.

## Notable operational differences

1. **Active browser sessions are invalidated on cutover:** Sessions are stored in memory (cookie name changes from `JSESSIONID` to `SESSION`). Logged-in browser users will transparently re-authenticate via their existing Keycloak SSO session on their next page load.
2. **Real-time WebSocket protocol:** `:micronaut` serves native JSON-over-WebSocket on `/ws` (replacing STOMP frames) and bundles the matching `chat.bundle.min.js` / `conversation.bundle.min.js` automatically. Open browser tabs reconnect after reloading the new versioned assets. If you serve static assets from a CDN or external directory, update them from `scripts/package-release.sh --micronaut <tag>`.
3. **Health endpoint:** `GET /actuator/health` returns `200 OK` (`{"status":"UP"}`) identically for load balancer and systemd health checks.
4. **Java/Spring-specific overrides:** If your `systemd` unit or environment file sets raw `SPRING_*` or `SERVER_TOMCAT_*` overrides instead of `ICHAT_*` / `SERVER_*` / `KEYCLOAK_*` variables, translate them before cutover:
   - `SPRING_DATASOURCE_URL` → `ICHAT_DB_URL`
   - `SPRING_DATASOURCE_USERNAME` → `ICHAT_DB_USERNAME`
   - `SPRING_DATASOURCE_PASSWORD` → `ICHAT_DB_PASSWORD`
   - `SPRING_PROFILES_ACTIVE=dev` → `MICRONAUT_ENVIRONMENTS=dev`
   - `SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES`: no equivalent override is needed for proxies on loopback, RFC 1918 private, link-local, CGNAT (`100.64.0.0/10`), or IPv6 ULA (`fc00::/7`) addresses, which are always trusted by `SecurityHeadersFilter.isTrustedProxy`; if your reverse proxy connects from a public IP outside those ranges, terminate TLS on a local/private hop instead.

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
2. **Back up PostgreSQL** (standard upgrade hygiene):
   ```bash
   pg_dump -Fc intellistream_chat > intellistream_chat-pre-micronaut.dump
   ```
3. **Stop the Spring Boot service, replace the JAR, and start Micronaut:**
   ```bash
   sudo systemctl stop intellistream-chat
   sudo cp micronaut/build/libs/intellistream-chat-micronaut-*-all.jar /opt/intellistream-chat/intellistream-chat.jar
   sudo systemctl start intellistream-chat
   ```
4. **Verify health & logs:**
   ```bash
   curl -fsS http://127.0.0.1:8080/actuator/health
   journalctl -u intellistream-chat -n 50 --no-pager
   ```
5. **Rollback (if needed):** Stop the service, put the previous Spring Boot JAR back in place, and start it — no database schema changes were made by the Micronaut upgrade.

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
