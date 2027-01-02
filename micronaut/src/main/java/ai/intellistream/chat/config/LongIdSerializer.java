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

import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.micronaut.core.type.Argument;
import io.micronaut.serde.Encoder;
import io.micronaut.serde.Serializer;
import jakarta.inject.Singleton;

import java.io.IOException;

/**
 * Serializes boxed {@link Long} values as JSON strings while leaving primitive {@code long} values
 * as JSON numbers, matching Spring's {@code JacksonConfig.longIdsAsStrings()}.
 *
 * <p>Entity identifiers ({@code id}, {@code channelId}, {@code parentId}, {@code messageId},
 * {@code conversationId}, etc.) use boxed {@link Long} so JavaScript never silently rounds values
 * past {@code Number.MAX_SAFE_INTEGER}; counters and versions ({@code replyCount},
 * {@code unreadCount}, {@code avatarVersion}, {@code sizeBytes}) use primitive {@code long} so
 * client-side arithmetic keeps working.
 */
@Singleton
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LongIdSerializer implements Serializer<Long> {

    private static final Serializer<Long> PRIMITIVE_SERIALIZER =
            (encoder, context, type, value) -> encoder.encodeLong(value);
    private static final Serializer<Long> BOXED_SERIALIZER =
            (encoder, context, type, value) -> encoder.encodeString(Long.toString(value));

    @Override
    public Serializer<Long> createSpecific(EncoderContext context, Argument<? extends Long> type) {
        if (type != null && type.getType() == long.class) {
            return PRIMITIVE_SERIALIZER;
        }
        return BOXED_SERIALIZER;
    }

    @Override
    public void serialize(Encoder encoder,
                          EncoderContext context,
                          Argument<? extends Long> type,
                          Long value) throws IOException {
        if (type != null && type.getType() == long.class) {
            encoder.encodeLong(value);
        } else {
            encoder.encodeString(Long.toString(value));
        }
    }
}
