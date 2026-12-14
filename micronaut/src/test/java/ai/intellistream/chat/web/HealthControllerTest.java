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

import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.http.HttpStatus;
import io.micronaut.transaction.SynchronousTransactionManager;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void returns503DownWithoutLeakingDbDetailsWhenConnectionAcquisitionFails() {
        SynchronousTransactionManager<Connection> tx = mock(SynchronousTransactionManager.class);
        JdbcOperations jdbc = mock(JdbcOperations.class);
        when(tx.executeRead(any())).thenThrow(
                new RuntimeException("HikariPool-1 - Connection to db.internal.test:5432 refused"));

        var controller = new HealthController(tx, jdbc);
        var response = controller.health();

        assertThat(response.code()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.getCode());
        assertThat(response.body()).isEqualTo(new HealthController.HealthResponse("DOWN"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void returns200UpWhenReadProbeSucceeds() {
        SynchronousTransactionManager<Connection> tx = mock(SynchronousTransactionManager.class);
        JdbcOperations jdbc = mock(JdbcOperations.class);
        when(tx.executeRead(any())).thenReturn(Boolean.TRUE);

        var controller = new HealthController(tx, jdbc);
        var response = controller.health();

        assertThat(response.code()).isEqualTo(HttpStatus.OK.getCode());
        assertThat(response.body()).isEqualTo(new HealthController.HealthResponse("UP"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void returns503DownWhenReadProbeReturnsFalseOrNull() {
        SynchronousTransactionManager<Connection> tx = mock(SynchronousTransactionManager.class);
        JdbcOperations jdbc = mock(JdbcOperations.class);
        var controller = new HealthController(tx, jdbc);

        when(tx.executeRead(any())).thenReturn(Boolean.FALSE);
        assertThat(controller.health().code()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.getCode());

        when(tx.executeRead(any())).thenReturn(null);
        assertThat(controller.health().code()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.getCode());
    }
}
