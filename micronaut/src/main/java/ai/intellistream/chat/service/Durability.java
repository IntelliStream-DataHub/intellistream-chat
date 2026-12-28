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
            run(action);
        }
    }

    public void committed() {
        Runnable pending;
        synchronized (this) {
            if (state != State.PENDING) return;
            state = State.COMMITTED;
            pending = action;
            action = null;
        }
        if (pending != null) {
            run(pending);
        }
    }

    public void failed() {
        synchronized (this) {
            if (state != State.PENDING) return;
            state = State.FAILED;
            action = null;
        }
    }

    private static void run(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("Post-commit action (message broadcast) failed", e);
        }
    }
}
