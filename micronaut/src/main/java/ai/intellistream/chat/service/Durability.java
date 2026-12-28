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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A one-shot "this message is now durable (or isn't)" signal, used to hold a broadcast back until
 * the row it describes has actually committed.
 */
public final class Durability {

    private static final Logger log = LoggerFactory.getLogger(Durability.class);

    private enum State { PENDING, COMMITTED, FAILED }

    private State state = State.PENDING;
    private Runnable action;
    private Runnable failureAction;

    public static Durability alreadyCommitted() {
        var handle = new Durability();
        handle.state = State.COMMITTED;
        return handle;
    }

    public void whenDurable(Runnable action) {
        boolean runNow;
        synchronized (this) {
            switch (state) {
                case PENDING -> {
                    this.action = action;
                    runNow = false;
                }
                case COMMITTED -> runNow = true;
                default -> runNow = false;
            }
        }
        if (runNow) {
            run(action, "Post-commit action (message broadcast) failed");
        }
    }

    public void whenFailed(Runnable action) {
        boolean runNow;
        synchronized (this) {
            switch (state) {
                case PENDING -> {
                    this.failureAction = action;
                    runNow = false;
                }
                case FAILED -> runNow = true;
                default -> runNow = false;
            }
        }
        if (runNow) {
            run(action, "Post-failure action (message error notice) failed");
        }
    }

    public void committed() {
        Runnable pending;
        synchronized (this) {
            if (state != State.PENDING) return;
            state = State.COMMITTED;
            pending = action;
            action = null;
            failureAction = null;
        }
        if (pending != null) {
            run(pending, "Post-commit action (message broadcast) failed");
        }
    }

    public void failed() {
        Runnable pendingFailure;
        synchronized (this) {
            if (state != State.PENDING) return;
            state = State.FAILED;
            action = null;
            pendingFailure = failureAction;
            failureAction = null;
        }
        if (pendingFailure != null) {
            run(pendingFailure, "Post-failure action (message error notice) failed");
        }
    }

    private static void run(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn(message, e);
        }
    }
}
