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

import ai.intellistream.chat.web.dto.AboutDto;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.version.VersionUtils;
import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TimeZone;
import java.util.function.Supplier;

/** Builds the About dialog payload, restricting runtime/component inventory to admins. */
@Singleton
public class AboutService {

    private static final Logger log = LoggerFactory.getLogger(AboutService.class);
    private static final String LICENSE = "Apache License 2.0";
    private static final String LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0";
    private static final String COPYRIGHT = "Copyright 2026 IntelliStream AS";

    private final DataSource dataSource;
    private final String appName;

    public AboutService(DataSource dataSource,
                        @Value("${ichat.branding.title:IntelliStream Chat}") String appName) {
        this.dataSource = DelegatingDataSource.unwrapDataSource(dataSource);
        this.appName = appName;
    }

    public AboutDto about(boolean includeDetail) {
        String version = manifestVersion();
        if (!includeDetail) {
            return new AboutDto(appName, version, null, LICENSE, LICENSE_URL, COPYRIGHT, null, null);
        }
        return new AboutDto(appName, version, null, LICENSE, LICENSE_URL, COPYRIGHT,
                serverInfo(), components());
    }

    private String manifestVersion() {
        var v = AboutService.class.getPackage().getImplementationVersion();
        return v != null ? v : "dev";
    }

    private AboutDto.ServerInfo serverInfo() {
        var runtime = ManagementFactory.getRuntimeMXBean();
        return new AboutDto.ServerInfo(
                System.getProperty("java.version"),
                System.getProperty("java.vendor"),
                System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version"),
                System.getProperty("os.name") + " " + System.getProperty("os.version"),
                System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory() / (1024 * 1024),
                runtime.getUptime() / 1000,
                ZoneId.systemDefault().getId() + " (" + TimeZone.getDefault().getDisplayName() + ")");
    }

    private List<AboutDto.Component> components() {
        var out = new ArrayList<AboutDto.Component>();
        add(out, "Micronaut", () -> VersionUtils.MICRONAUT_VERSION);
        add(out, "Netty", () -> pkgVersion("io.netty.channel.Channel", "io.netty", "netty-transport"));
        add(out, "Micronaut Data JDBC", () -> pkgVersion("io.micronaut.data.jdbc.runtime.JdbcOperations", "io.micronaut.data", "micronaut-data-jdbc"));
        add(out, "PostgreSQL", this::databaseVersion);
        add(out, "PostgreSQL JDBC", () -> pkgVersion("org.postgresql.Driver", "org.postgresql", "postgresql"));
        add(out, "Flyway", () -> pkgVersion("org.flywaydb.core.Flyway", "org.flywaydb", "flyway-core"));
        add(out, "Apache Lucene", () -> org.apache.lucene.util.Version.LATEST.toString());
        add(out, "CommonMark", () -> pkgVersion("org.commonmark.parser.Parser", "org.commonmark", "commonmark"));
        add(out, "jsoup", () -> pkgVersion("org.jsoup.nodes.Document", "org.jsoup", "jsoup"));
        add(out, "Apache Tika", () -> pkgVersion("org.apache.tika.Tika", "org.apache.tika", "tika-core"));
        add(out, "HikariCP", () -> pkgVersion("com.zaxxer.hikari.HikariDataSource", "com.zaxxer", "HikariCP"));
        add(out, "Thymeleaf", () -> pkgVersion("org.thymeleaf.TemplateEngine", "org.thymeleaf", "thymeleaf"));
        return out;
    }

    private void add(List<AboutDto.Component> out, String name, Supplier<@Nullable String> lookup) {
        try {
            out.add(new AboutDto.Component(name, lookup.get()));
        } catch (Throwable t) {
            log.debug("About: no version for {} ({})", name, t.toString());
        }
    }

    private @Nullable String pkgVersion(String className, String groupId, String artifactId) {
        Class<?> type;
        try {
            type = Class.forName(className);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
        var fromManifest = type.getPackage().getImplementationVersion();
        if (fromManifest != null) return fromManifest;

        var resource = "META-INF/maven/" + groupId + "/" + artifactId + "/pom.properties";
        try (var in = type.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) return null;
            var props = new Properties();
            props.load(in);
            return props.getProperty("version");
        } catch (IOException e) {
            log.debug("About: could not read {}", resource, e);
            return null;
        }
    }

    private @Nullable String databaseVersion() {
        try (var conn = dataSource.getConnection()) {
            return conn.getMetaData().getDatabaseProductVersion();
        } catch (SQLException e) {
            log.debug("About: could not read the database version", e);
            return null;
        }
    }
}
