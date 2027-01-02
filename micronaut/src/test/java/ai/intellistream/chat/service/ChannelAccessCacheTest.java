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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Tenant;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ChannelAccessCacheTest {

    private static Channel channel(long id, ChannelType type) {
        return new Channel(id, Tenant.DEFAULT_TENANT_ID, "ch-" + id, "Channel " + id, null, type, 1L, Instant.now(), null, null, null);
    }

    @Test
    void evictionDuringInFlightLoadPreventsStaleChannelFromBeingCached() throws Exception {
        var cache = new ChannelAccessCache(60, 1024);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();

        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<Channel> firstLoad = exec.submit(() -> cache.channel(42L, id -> {
                loads.incrementAndGet();
                loaderEntered.countDown();
                try {
                    releaseLoader.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return channel(id, ChannelType.PUBLIC);
            }));

            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // Channel flipped from PUBLIC -> PRIVATE and evicted while loader was in flight
            cache.evictChannel(42L);
            releaseLoader.countDown();

            assertThat(firstLoad.get(5, TimeUnit.SECONDS).type()).isEqualTo(ChannelType.PUBLIC);

            // Next lookup MUST NOT see the stale PUBLIC value — it must re-load PRIVATE
            Channel fresh = cache.channel(42L, id -> {
                loads.incrementAndGet();
                return channel(id, ChannelType.PRIVATE);
            });
            assertThat(fresh.type()).isEqualTo(ChannelType.PRIVATE);
            assertThat(loads.get()).isEqualTo(2);
        } finally {
            releaseLoader.countDown();
            exec.shutdownNow();
        }
    }

    @Test
    void rememberWriteAccessWithStaleVersionIsIgnoredAfterEvictMember() {
        var cache = new ChannelAccessCache(60, 1024);
        long versionBeforeCheck = cache.currentVersion();

        // Member is kicked while DB check was in flight
        cache.evictMember(10L, 7L);

        // Attempt to cache positive write access using the stale pre-kick version MUST be ignored
        cache.rememberWriteAccess(10L, 7L, versionBeforeCheck);
        assertThat(cache.hasWriteAccess(10L, 7L)).isFalse();

        // Fresh version succeeds
        long currentVersion = cache.currentVersion();
        cache.rememberWriteAccess(10L, 7L, currentVersion);
        assertThat(cache.hasWriteAccess(10L, 7L)).isTrue();
    }

    @Test
    void concurrentMissesCoalesceIntoSingleLoaderCall() throws Exception {
        var cache = new ChannelAccessCache(60, 1024);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();

        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<Channel> f1 = exec.submit(() -> cache.channel(99L, id -> {
                loads.incrementAndGet();
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return channel(id, ChannelType.PUBLIC);
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<Channel> f2 = exec.submit(() -> cache.channel(99L, id -> {
                loads.incrementAndGet();
                return channel(id, ChannelType.PUBLIC);
            }));
            Thread.sleep(50);
            release.countDown();

            assertThat(f1.get(5, TimeUnit.SECONDS).id()).isEqualTo(99L);
            assertThat(f2.get(5, TimeUnit.SECONDS).id()).isEqualTo(99L);
            assertThat(loads.get()).isEqualTo(1);
        } finally {
            release.countDown();
            exec.shutdownNow();
        }
    }
}
