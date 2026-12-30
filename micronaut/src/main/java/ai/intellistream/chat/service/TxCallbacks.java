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

import io.micronaut.transaction.TransactionStatus;
import io.micronaut.transaction.support.TransactionSynchronization;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registers guarded post-commit hooks on Micronaut's {@link TransactionStatus} so cache evictions,
 * WebSocket broadcasts, search index updates, and file cleanups run strictly after the surrounding
 * transaction actually commits — and a failure in one hook never prevents later hooks from running.
 */
public final class TxCallbacks {

    private static final Logger log = LoggerFactory.getLogger(TxCallbacks.class);

    private TxCallbacks() {}

    public static void afterCommit(@Nullable TransactionStatus<?> status, Runnable action) {
        Runnable guarded = () -> {
            try {
                action.run();
            } catch (RuntimeException ex) {
                log.warn("Post-commit callback failed: {}", ex.getMessage(), ex);
            }
        };
        if (status != null) {
            status.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    guarded.run();
                }
            });
        } else {
            guarded.run();
        }
    }

    public static void afterRollback(@Nullable TransactionStatus<?> status, Runnable action) {
        if (status == null) return;
        status.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(Status completionStatus) {
                if (completionStatus == Status.ROLLED_BACK) {
                    try {
                        action.run();
                    } catch (RuntimeException ex) {
                        log.warn("Post-rollback cleanup failed: {}", ex.getMessage(), ex);
                    }
                }
            }
        });
    }
}
