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

package ai.intellistream.chat.config;

import io.micronaut.context.env.PropertySource;
import io.micronaut.core.type.Argument;
import io.micronaut.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Optional secret-backend loader for HashiCorp Vault / OpenBao KV-v2.
 *
 * <p>Runs in {@link ai.intellistream.chat.ChatApplication#main(String[])} before the Micronaut
 * {@code ApplicationContext} starts so database, read-replica, Keycloak OIDC, and SMTP secrets
 * override {@code application.yml}, environment variables, and system properties with identical
 * key names and fail-fast semantics to the Spring Boot {@code VaultEnvironmentPostProcessor}.
 *
 * <p>When {@code ichat.vault.enabled} / {@code ICHAT_VAULT_ENABLED} is absent or false this is a
 * complete no-op.
 */
public final class VaultBootstrap {

    private static final Logger log = LoggerFactory.getLogger(VaultBootstrap.class);

    /** Property-source name exposed in Micronaut's Environment. */
    public static final String SOURCE_NAME = "intellistream-vault";

    /** Higher than CLI (0), system properties (-100), env vars (-200), and YAML (-300). */
    public static final int PROPERTY_SOURCE_ORDER = 1000;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    /** Recognised Vault KV-v2 record keys, identical to the Spring Boot deployment. */
    static final List<String> RECOGNISED_KEYS = List.of(
            "db.url", "db.username", "db.password",
            "db.replica-enabled", "db.replica-url", "db.replica-username", "db.replica-password",
            "keycloak.client-id", "keycloak.client-secret", "keycloak.issuer-uri",
            "mail.enabled", "mail.host", "mail.port", "mail.username", "mail.password",
            "mail.security", "mail.ssl-trust", "mail.from", "mail.from-name",
            "mail.subject", "mail.base-url",
            "mail.default-unread-delay-minutes", "mail.default-repeat-delay-minutes");

    private static final Argument<Map<String, Object>> MAP_ARG =
            Argument.mapOf(String.class, Object.class);

    private VaultBootstrap() {}

    /**
     * Load Vault KV-v2 secrets if enabled via CLI args, JVM system properties, or environment
     * variables, returning a high-priority Micronaut {@link PropertySource}.
     */
    public static Optional<PropertySource> loadPropertySource(String[] args) {
        Map<String, String> cli = parseCliArgs(args);
        return loadPropertySource(key -> resolveSetting(key, cli, System::getProperty, System::getenv));
    }

    /** Testable entry point taking an arbitrary property lookup function. */
    static Optional<PropertySource> loadPropertySource(Function<String, String> lookup) {
        if (!Boolean.parseBoolean(nullToEmpty(lookup.apply("ichat.vault.enabled")).trim())) {
            return Optional.empty();
        }
        String uri = lookup.apply("ichat.vault.uri");
        String path = defaultIfBlank(lookup.apply("ichat.vault.path"), "intellistream-chat");
        if (isBlank(uri)) {
            throw new IllegalStateException("ichat.vault.enabled=true but ichat.vault.uri is missing");
        }
        URI base = parseVaultUri(uri);
        Credential credential = Credential.resolve(lookup);
        JsonMapper mapper = JsonMapper.createDefault();

        log.info("Vault / OpenBao secret backend enabled: uri={}, path={}, auth={}", uri.trim(), path,
                credential.token != null ? "token"
                        : "AppRole (mount '" + credential.approlePath + "', role-id " + credential.roleId + ")");

        Map<String, Object> secrets;
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            if (credential.token != null) {
                secrets = fetchKvV2(client, mapper, base, credential.token, path);
            } else {
                String minted = loginAppRole(client, mapper, base,
                        credential.approlePath, credential.roleId, credential.secretId);
                try {
                    secrets = fetchKvV2(client, mapper, base, minted, path);
                } finally {
                    revokeSelf(client, base, minted);
                }
            }
        }

        List<String> found = RECOGNISED_KEYS.stream()
                .filter(k -> secrets.get(k) != null)
                .toList();
        List<String> ignored = secrets.keySet().stream()
                .filter(k -> !RECOGNISED_KEYS.contains(k))
                .sorted()
                .toList();
        Map<String, Object> mapped = mapToMicronautProperties(secrets);
        if (mapped.isEmpty()) {
            log.warn("Vault path {} contained none of the recognised keys {}{}; leaving env-var defaults in place.",
                    path, RECOGNISED_KEYS, ignored.isEmpty() ? "" : " (ignored: " + ignored + ")");
            return Optional.empty();
        }
        log.info("Vault configuration loaded successfully: {} recognised key(s) at path {} {} -> overriding {}{}",
                found.size(), path, found, mapped.keySet(),
                ignored.isEmpty() ? "" : "; ignored " + ignored.size() + " unrecognised key(s) " + ignored);
        return Optional.of(PropertySource.of(SOURCE_NAME, mapped, PROPERTY_SOURCE_ORDER));
    }

    /**
     * Translate the 23 recognised Vault KV-v2 keys into Micronaut property names. Unknown keys are
     * dropped intentionally so typos do not pollute configuration.
     */
    static Map<String, Object> mapToMicronautProperties(Map<String, Object> secrets) {
        Map<String, Object> out = new LinkedHashMap<>();
        copyIfPresent(secrets, "db.url", out, "datasources.default.url");
        copyIfPresent(secrets, "db.username", out, "datasources.default.username");
        copyIfPresent(secrets, "db.password", out, "datasources.default.password");

        copyIfPresent(secrets, "db.replica-enabled", out, "ichat.datasource.replica.enabled");
        copyIfPresent(secrets, "db.replica-url", out, "ichat.datasource.replica.url");
        copyIfPresent(secrets, "db.replica-username", out, "ichat.datasource.replica.username");
        copyIfPresent(secrets, "db.replica-password", out, "ichat.datasource.replica.password");

        copyIfPresent(secrets, "keycloak.client-id", out, "ichat.security.keycloak.client-id");
        copyIfPresent(secrets, "keycloak.client-id",
                out, "micronaut.security.oauth2.clients.keycloak.client-id");
        copyIfPresent(secrets, "keycloak.client-secret",
                out, "micronaut.security.oauth2.clients.keycloak.client-secret");
        copyIfPresent(secrets, "keycloak.issuer-uri", out, "ichat.security.keycloak.issuer-uri");

        copyIfPresent(secrets, "mail.enabled", out, "ichat.mail.enabled");
        copyIfPresent(secrets, "mail.host", out, "ichat.mail.host");
        copyIfPresent(secrets, "mail.port", out, "ichat.mail.port");
        copyIfPresent(secrets, "mail.username", out, "ichat.mail.username");
        copyIfPresent(secrets, "mail.password", out, "ichat.mail.password");
        copyIfPresent(secrets, "mail.security", out, "ichat.mail.security");
        copyIfPresent(secrets, "mail.ssl-trust", out, "ichat.mail.ssl-trust");
        copyIfPresent(secrets, "mail.from", out, "ichat.mail.from");
        copyIfPresent(secrets, "mail.from-name", out, "ichat.mail.from-name");
        copyIfPresent(secrets, "mail.subject", out, "ichat.mail.subject");
        copyIfPresent(secrets, "mail.base-url", out, "ichat.mail.base-url");
        copyIfPresent(secrets, "mail.default-unread-delay-minutes",
                out, "ichat.mail.default-unread-delay-minutes");
        copyIfPresent(secrets, "mail.default-repeat-delay-minutes",
                out, "ichat.mail.default-repeat-delay-minutes");
        return out;
    }

    record Credential(String token, String roleId, String secretId, String approlePath) {
        static Credential resolve(Function<String, String> lookup) {
            String token = lookup.apply("ichat.vault.token");
            String roleId = lookup.apply("ichat.vault.role-id");
            String roleIdFile = lookup.apply("ichat.vault.role-id-file");
            String secretId = lookup.apply("ichat.vault.secret-id");
            String secretIdFile = lookup.apply("ichat.vault.secret-id-file");
            String approlePath = defaultIfBlank(lookup.apply("ichat.vault.approle-path"), "approle");

            boolean hasToken = !isBlank(token);
            boolean hasAppRole = !isBlank(roleId) || !isBlank(roleIdFile)
                    || !isBlank(secretId) || !isBlank(secretIdFile);
            if (hasToken && hasAppRole) {
                throw new IllegalStateException("ichat.vault.token and an AppRole (ichat.vault.role-id / "
                        + "secret-id, or their -file variants) are both set; configure one credential, not two");
            }
            if (!hasToken && !hasAppRole) {
                throw new IllegalStateException("ichat.vault.enabled=true but no credential is set: "
                        + "either ichat.vault.token, or ichat.vault.role-id with ichat.vault.secret-id "
                        + "(each may be given as a -file instead)");
            }
            if (hasToken) {
                return new Credential(token.trim(), null, null, null);
            }
            roleId = valueOrFile("ichat.vault.role-id", roleId, roleIdFile);
            secretId = valueOrFile("ichat.vault.secret-id", secretId, secretIdFile);
            if (isBlank(roleId) || isBlank(secretId)) {
                throw new IllegalStateException("AppRole auth needs both ichat.vault.role-id and "
                        + "ichat.vault.secret-id (or their -file variants)");
            }
            String cleanMount = approlePath.trim().replaceAll("^/+|/+$", "");
            if (cleanMount.isEmpty()) {
                throw new IllegalStateException("ichat.vault.approle-path must not be blank");
            }
            return new Credential(null, roleId.trim(), secretId.trim(), cleanMount);
        }

        private static String valueOrFile(String property, String value, String file) {
            if (isBlank(file)) {
                return value;
            }
            if (!isBlank(value)) {
                throw new IllegalStateException(property + " and " + property + "-file are both set; configure one");
            }
            try {
                String read = Files.readString(Path.of(file.trim())).strip();
                if (read.isEmpty()) {
                    throw new IllegalStateException(property + "-file " + file + " is empty");
                }
                return read;
            } catch (IOException e) {
                throw new IllegalStateException("Could not read " + property + "-file " + file
                        + ": " + e.getMessage(), e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static String loginAppRole(HttpClient client, JsonMapper mapper, URI vaultUri,
                                       String approlePath, String roleId, String secretId) {
        String url = baseUrl(vaultUri) + "/v1/auth/" + approlePath + "/login";
        try {
            byte[] payload = mapper.writeValueAsBytes(Map.of("role_id", roleId, "secret_id", secretId));
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("AppRole login at " + url + " was refused (HTTP "
                        + resp.statusCode() + "): " + resp.body());
            }
            Map<String, Object> body = mapper.readValue(resp.body(), MAP_ARG);
            Map<String, Object> auth = body == null ? null : (Map<String, Object>) body.get("auth");
            Object token = auth == null ? null : auth.get("client_token");
            if (token == null || token.toString().isBlank()) {
                throw new IllegalStateException("AppRole login at " + url + " returned no client_token");
            }
            return token.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AppRole login at " + url + " was interrupted", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("AppRole login at " + url + " failed: " + e.getMessage(), e);
        }
    }

    private static void revokeSelf(HttpClient client, URI vaultUri, String token) {
        String url = baseUrl(vaultUri) + "/v1/auth/token/revoke-self";
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("X-Vault-Token", token)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<Void> resp = client.send(req, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("Could not revoke the AppRole-minted Vault token (HTTP {}); it will expire on its own TTL",
                        resp.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while revoking AppRole-minted Vault token; it will expire on its own TTL");
        } catch (Exception e) {
            log.warn("Could not revoke the AppRole-minted Vault token ({}); it will expire on its own TTL",
                    e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fetchKvV2(HttpClient client, JsonMapper mapper,
                                                 URI vaultUri, String token, String path) {
        String trimmed = path == null ? "" : path.trim();
        if (trimmed.isEmpty() || trimmed.endsWith("/")) {
            throw new IllegalStateException("ichat.vault.path '" + path + "' is invalid");
        }
        String cleanPath = trimmed.replaceAll("^/+", "");
        if (cleanPath.isEmpty()) {
            throw new IllegalStateException("ichat.vault.path must not be blank");
        }
        int slash = cleanPath.indexOf('/');
        String mount = slash < 0 ? "secret" : cleanPath.substring(0, slash);
        String key = slash < 0 ? cleanPath : cleanPath.substring(slash + 1);
        if (mount.isBlank() || key.isBlank() || key.startsWith("/")) {
            throw new IllegalStateException("ichat.vault.path '" + path + "' is invalid");
        }
        String url = baseUrl(vaultUri) + "/v1/" + mount + "/data/" + key;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("X-Vault-Token", token)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Could not load secrets from Vault at " + url
                        + " (HTTP " + resp.statusCode() + ")");
            }
            if (isBlank(resp.body())) {
                throw new IllegalStateException("Vault returned an empty body for " + url);
            }
            Map<String, Object> body = mapper.readValue(resp.body(), MAP_ARG);
            if (body == null) {
                throw new IllegalStateException("Vault returned an empty body for " + url);
            }
            Map<String, Object> data = (Map<String, Object>) body.get("data");
            if (data == null) {
                throw new IllegalStateException("Vault response missing 'data' wrapper at " + url);
            }
            Map<String, Object> inner = (Map<String, Object>) data.get("data");
            if (inner == null) {
                throw new IllegalStateException("Vault KV-v2 response missing 'data.data' inner block at " + url);
            }
            return inner;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading secrets from Vault at " + url, e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not load secrets from Vault at " + url + ": "
                    + e.getMessage(), e);
        }
    }

    private static URI parseVaultUri(String raw) {
        try {
            URI u = URI.create(raw.trim());
            String scheme = u.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || isBlank(u.getHost())) {
                throw new IllegalStateException("ichat.vault.uri must be an http(s) URL, got: " + raw);
            }
            return u;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("ichat.vault.uri is not a valid URI: " + raw, e);
        }
    }

    static Map<String, String> parseCliArgs(String[] args) {
        Map<String, String> out = new LinkedHashMap<>();
        if (args == null) return out;
        for (String arg : args) {
            if (arg == null) continue;
            if (arg.startsWith("--") && arg.contains("=")) {
                int eq = arg.indexOf('=');
                String k = arg.substring(2, eq).trim();
                String v = arg.substring(eq + 1);
                if (!k.isEmpty()) out.put(k, v);
            } else if (arg.startsWith("-D") && arg.contains("=")) {
                int eq = arg.indexOf('=');
                String k = arg.substring(2, eq).trim();
                String v = arg.substring(eq + 1);
                if (!k.isEmpty()) out.put(k, v);
            }
        }
        return out;
    }

    static String resolveSetting(String propName,
                                 Map<String, String> cli,
                                 Function<String, String> sysProps,
                                 Function<String, String> envVars) {
        String v = cli.get(propName);
        if (v != null) return v;
        v = sysProps.apply(propName);
        if (v != null) return v;
        String envKey = toEnvName(propName);
        return envVars.apply(envKey);
    }

    static String toEnvName(String propName) {
        return propName.toUpperCase(java.util.Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    private static String baseUrl(URI vaultUri) {
        return vaultUri.toString().replaceAll("/+$", "");
    }

    private static void copyIfPresent(Map<String, Object> src, String srcKey,
                                      Map<String, Object> dst, String dstKey) {
        if (src.containsKey(srcKey) && src.get(srcKey) != null) {
            dst.put(dstKey, src.get(srcKey));
        }
    }

    private static String defaultIfBlank(String value, String fallback) {
        return isBlank(value) ? fallback : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
