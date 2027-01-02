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

package ai.intellistream.chat.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;

/** Per-stage timers for the message write path ({@code ichat.write.stage}). */
@Singleton
public class WritePathMetrics {

    public final Timer resolveUser;
    public final Timer loadChannel;
    public final Timer slashDispatch;
    public final Timer persist;
    public final Timer accessCheck;
    public final Timer insert;
    public final Timer mentionSync;
    public final Timer index;
    public final Timer enqueue;
    public final Timer mentionReadback;
    public final Timer pollLookup;
    public final Timer render;
    public final Timer broadcast;
    public final Timer total;

    public WritePathMetrics(@Nullable MeterRegistry registry) {
        MeterRegistry target = registry != null ? registry : new SimpleMeterRegistry();
        this.resolveUser = stage(target, "resolve-user");
        this.loadChannel = stage(target, "load-channel");
        this.slashDispatch = stage(target, "slash-dispatch");
        this.persist = stage(target, "persist");
        this.accessCheck = stage(target, "persist.access-check");
        this.insert = stage(target, "persist.insert");
        this.mentionSync = stage(target, "persist.mention-sync");
        this.index = stage(target, "persist.index");
        this.enqueue = stage(target, "persist.enqueue");
        this.mentionReadback = stage(target, "mention-readback");
        this.pollLookup = stage(target, "poll-lookup");
        this.render = stage(target, "render");
        this.broadcast = stage(target, "broadcast");
        this.total = stage(target, "total");
    }

    private static Timer stage(MeterRegistry registry, String stage) {
        return Timer.builder("ichat.write.stage")
                .description("Per-stage cost of handling one inbound chat message")
                .tag("stage", stage)
                .register(registry);
    }

    public Lap lap() {
        return new Lap();
    }

    public static final class Lap {
        private final long start = System.nanoTime();
        private long last = start;

        public void mark(Timer timer) {
            long now = System.nanoTime();
            timer.record(now - last, TimeUnit.NANOSECONDS);
            last = now;
        }

        public void finish(Timer timer) {
            timer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }
}
