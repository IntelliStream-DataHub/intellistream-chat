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

package ai.intellistream.chat.secretshare;

import ai.intellistream.chat.repository.SecretShareRepository;
import io.micronaut.scheduling.annotation.Scheduled;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.time.Instant;

/** Clears expired secret ciphertexts and deletes ended rows past retention. */
@Singleton
public class SecretShareSweeper {

    private static final Logger log = LoggerFactory.getLogger(SecretShareSweeper.class);

    private final SecretShareRepository repo;
    private final SecretShareProperties props;
    private final SynchronousTransactionManager<Connection> txManager;

    public SecretShareSweeper(SecretShareRepository repo,
                              SecretShareProperties props,
                              SynchronousTransactionManager<Connection> txManager) {
        this.repo = repo;
        this.props = props;
        this.txManager = txManager;
    }

    public record Swept(int payloadsCleared, int rowsDeleted) {}

    @Scheduled(fixedDelay = "${ichat.secrets.sweep-ms:300000}ms",
               initialDelay = "${ichat.secrets.sweep-initial-delay-ms:60000}ms")
    public void sweepScheduled() {
        try {
            var swept = sweep(Instant.now());
            if (swept.payloadsCleared() > 0 || swept.rowsDeleted() > 0) {
                log.info("Secrets: cleared {} expired payloads, deleted {} ended secrets",
                        swept.payloadsCleared(), swept.rowsDeleted());
            }
        } catch (RuntimeException e) {
            log.warn("Secret sweep failed; will retry on the next run", e);
        }
    }

    public Swept sweep(Instant now) {
        long cleared = txManager.executeWrite(status -> repo.clearExpiredPayloads(now));
        long deleted = txManager.executeWrite(status -> repo.deleteEndedBefore(now.minus(props.getRetention())));
        return new Swept((int) cleared, (int) deleted);
    }
}
