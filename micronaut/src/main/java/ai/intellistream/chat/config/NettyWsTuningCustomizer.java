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

import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.http.server.netty.NettyServerCustomizer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import jakarta.inject.Singleton;

/**
 * Sets Netty's per-connection outbound write-buffer watermark to 256 KiB low / 512 KiB high
 * (matching Spring's 512 KiB per-session send buffer cap) so brief bursts or large rendered
 * messages buffer cleanly while genuinely stalled consumers trip {@code isWritable() == false}
 * and are evicted with 1013 to trigger client reconnect + backfill.
 */
@Singleton
public class NettyWsTuningCustomizer implements BeanCreatedEventListener<NettyServerCustomizer.Registry> {

    public static final int LOW_WATER_MARK = 256 * 1024;
    public static final int HIGH_WATER_MARK = 512 * 1024;
    private static final WriteBufferWaterMark WATER_MARK =
            new WriteBufferWaterMark(LOW_WATER_MARK, HIGH_WATER_MARK);

    @Override
    public NettyServerCustomizer.Registry onCreated(BeanCreatedEvent<NettyServerCustomizer.Registry> event) {
        NettyServerCustomizer.Registry registry = event.getBean();
        registry.register(new NettyServerCustomizer() {
            @Override
            public NettyServerCustomizer specializeForChannel(Channel channel, ChannelRole role) {
                if (role == ChannelRole.CONNECTION) {
                    channel.config().setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WATER_MARK);
                }
                return this;
            }
        });
        return registry;
    }
}
