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

import ai.intellistream.chat.config.ReadReplicaRoutingDataSource;
import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.rules.SecurityRule;
import io.micronaut.serde.annotation.Serdeable;
import io.micronaut.transaction.SynchronousTransactionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;

/**
 * Operational health probe at {@code /actuator/health} (matching existing systemd/proxy configs)
 * verifying database connectivity without exposing internal details.
 *
 * <p>Deliberately uses programmatic transaction boundaries inside {@code try/catch} rather than
 * AOP annotations on the controller method so a DB outage returns {@code 503 {"status":"DOWN"}}
 * instead of HTTP 500 with a Hikari/PgJDBC message. Always probes the primary via
 * {@link SynchronousTransactionManager#executeWrite}, and when optional read-replica routing is
 * active, probes the replica via {@link SynchronousTransactionManager#executeRead} as well so a
 * primary outage cannot be masked by a reachable standby.
 */
@Controller
@Secured(SecurityRule.IS_ANONYMOUS)
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final SynchronousTransactionManager<Connection> txManager;
    private final JdbcOperations jdbc;
    private final boolean replicaRoutingActive;

    public HealthController(SynchronousTransactionManager<Connection> txManager,
                            JdbcOperations jdbc,
                            DataSource dataSource) {
        this.txManager = txManager;
        this.jdbc = jdbc;
        this.replicaRoutingActive =
                DelegatingDataSource.unwrapDataSource(dataSource) instanceof ReadReplicaRoutingDataSource;
    }

    @Get("/actuator/health")
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<HealthResponse> health() {
        try {
            Boolean primaryOk = txManager.executeWrite(status -> probeSelectOne());
            if (!Boolean.TRUE.equals(primaryOk)) {
                return HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE).body(new HealthResponse("DOWN"));
            }
            if (replicaRoutingActive) {
                Boolean replicaOk = txManager.executeRead(status -> probeSelectOne());
                if (!Boolean.TRUE.equals(replicaOk)) {
                    return HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE).body(new HealthResponse("DOWN"));
                }
            }
            return HttpResponse.ok(new HealthResponse("UP"));
        } catch (Exception ex) {
            log.warn("Database health probe failed: {}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        return HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE).body(new HealthResponse("DOWN"));
    }

    private Boolean probeSelectOne() {
        return jdbc.prepareStatement("SELECT 1", ps -> {
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        });
    }

    @Serdeable
    public record HealthResponse(String status) {}
}
