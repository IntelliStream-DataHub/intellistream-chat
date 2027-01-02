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

import com.zaxxer.hikari.HikariDataSource;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.core.order.Ordered;
import io.micronaut.runtime.event.annotation.EventListener;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Wires an optional second HikariCP pool against a Postgres read replica when
 * {@code ichat.datasource.replica.enabled=true}.
 *
 * <p>Runs at {@link Ordered#HIGHEST_PRECEDENCE} so it wraps the primary {@code default}
 * {@link HikariDataSource} <em>before</em> Micronaut Data JDBC's {@code ContextualAwareDataSource}
 * wraps the bean. As a result, {@code @ReadOnly} / {@code txManager.executeRead(...)} route to
 * {@code ichat-reader}, while writes, {@code txManager.executeWrite(...)}, Flyway migrations, and
 * raw JDBC stay on {@code ichat-writer}.
 */
@Singleton
@Requires(property = "ichat.datasource.replica.enabled", value = "true")
public final class ReadReplicaDataSourceConfig
        implements BeanCreatedEventListener<DataSource>, Ordered {

    private static final Logger log = LoggerFactory.getLogger(ReadReplicaDataSourceConfig.class);

    private final ReadReplicaProperties replica;
    private final AtomicReference<HikariDataSource> readerRef = new AtomicReference<>();

    public ReadReplicaDataSourceConfig(ReadReplicaProperties replica) {
        this.replica = replica;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public DataSource onCreated(BeanCreatedEvent<DataSource> event) {
        String name = event.getBeanIdentifier().getName();
        DataSource bean = event.getBean();
        if (!("default".equalsIgnoreCase(name) || "primary".equalsIgnoreCase(name))) {
            return bean;
        }
        if (bean instanceof ReadReplicaRoutingDataSource) {
            return bean;
        }
        if (!replica.hasUrl()) {
            throw new IllegalStateException(
                    "ichat.datasource.replica.enabled=true but ichat.datasource.replica.url is not set");
        }

        String primaryDriver = "org.postgresql.Driver";
        String primaryUser = null;
        String primaryPass = null;
        int primaryMaxPool = 20;
        int primaryMinIdle = 5;

        if (bean instanceof HikariDataSource hikari) {
            if (hikari.getDriverClassName() != null && !hikari.getDriverClassName().isBlank()) {
                primaryDriver = hikari.getDriverClassName();
            }
            primaryUser = hikari.getUsername();
            primaryPass = hikari.getPassword();
            if (hikari.getMaximumPoolSize() > 0) primaryMaxPool = hikari.getMaximumPoolSize();
            if (hikari.getMinimumIdle() >= 0) primaryMinIdle = hikari.getMinimumIdle();
        }

        // No-arg HikariDataSource initializes its pool lazily on first checkout (matching Spring's
        // DataSourceBuilder) and initializationFailTimeout=-1 ensures an unreachable replica at boot
        // does not abort primary startup or Flyway migrations; onStartup logs a warning instead.
        HikariDataSource reader = new HikariDataSource();
        reader.setJdbcUrl(replica.getUrl().trim());
        reader.setDriverClassName(primaryDriver);
        reader.setUsername(blankTo(replica.getUsername(), primaryUser));
        reader.setPassword(blankToRaw(replica.getPassword(), primaryPass));
        reader.setInitializationFailTimeout(-1L);

        ReadReplicaProperties.Hikari h = replica.getHikari();
        reader.setReadOnly(h.isReadOnly());
        reader.setPoolName(blankTo(h.getPoolName(), "ichat-reader"));
        int maxPool = h.getMaximumPoolSize() != null ? h.getMaximumPoolSize() : primaryMaxPool;
        reader.setMaximumPoolSize(maxPool);
        reader.setMinimumIdle(h.getMinimumIdle() != null
                ? h.getMinimumIdle()
                : Math.min(primaryMinIdle, maxPool));
        if (h.getConnectionTimeout() != null) reader.setConnectionTimeout(h.getConnectionTimeout());
        if (h.getIdleTimeout() != null) reader.setIdleTimeout(h.getIdleTimeout());
        if (h.getMaxLifetime() != null) reader.setMaxLifetime(h.getMaxLifetime());

        HikariDataSource previous = readerRef.getAndSet(reader);
        if (previous != null) {
            previous.close();
        }
        return new ReadReplicaRoutingDataSource(bean, reader);
    }

    /**
     * Logs replica routing status on startup and checks {@code pg_is_in_recovery()} so a replica
     * URL accidentally pointing at the primary produces a clear warning without blocking startup.
     */
    @EventListener
    public void onStartup(StartupEvent event) {
        HikariDataSource reader = readerRef.get();
        if (reader == null) {
            return;
        }
        log.info("Read replica active — @ReadOnly / executeRead routes to {} (pool max {})",
                reader.getJdbcUrl(), reader.getMaximumPoolSize());
        try (Connection connection = reader.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT pg_is_in_recovery()");
             ResultSet rs = statement.executeQuery()) {
            if (rs.next() && !rs.getBoolean(1)) {
                log.warn("Replica at {} reports pg_is_in_recovery() = false — it is not a standby. "
                        + "Check ichat.datasource.replica.url; as configured, read and write pools "
                        + "are both hitting the same server.", reader.getJdbcUrl());
            }
        } catch (Exception e) {
            log.warn("Could not verify the read replica at {} — read-only transactions will fail "
                    + "until it is reachable", reader.getJdbcUrl(), e);
        }
    }

    @PreDestroy
    public void close() {
        HikariDataSource reader = readerRef.getAndSet(null);
        if (reader != null) {
            reader.close();
        }
    }

    private static String blankTo(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    /** Preserves leading/trailing whitespace in passwords when explicitly configured. */
    private static String blankToRaw(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
