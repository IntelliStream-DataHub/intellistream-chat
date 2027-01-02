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

package ai.intellistream.chat.calls;

import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Singleton
public class CallScheduler {

    private static final Logger log = LoggerFactory.getLogger(CallScheduler.class);

    private final CallService calls;

    public CallScheduler(CallService calls) {
        this.calls = calls;
    }

    @Scheduled(fixedDelay = "${ichat.calls.sweep-ms:2000}ms")
    public void sweep() {
        try {
            calls.sweepTimeouts();
        } catch (RuntimeException e) {
            log.warn("Call timeout sweep failed", e);
        }
    }
}
