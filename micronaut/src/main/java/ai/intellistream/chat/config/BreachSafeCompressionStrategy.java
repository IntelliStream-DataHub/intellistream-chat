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

import io.micronaut.context.annotation.Replaces;
import io.micronaut.http.server.netty.HttpCompressionStrategy;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import jakarta.inject.Singleton;

import java.util.Locale;
import java.util.Set;

/**
 * BREACH-hardened HTTP compression strategy matching Spring's {@code server.compression.mime-types}:
 * compresses static/API payload types >= 1 KiB while deliberately excluding {@code text/html} so
 * CSRF-bearing HTML responses (e.g. {@code /search?q=...}) cannot become a compression oracle.
 */
@Singleton
@Replaces(HttpCompressionStrategy.class)
public final class BreachSafeCompressionStrategy implements HttpCompressionStrategy {

    private static final int MIN_COMPRESS_BYTES = 1024;
    private static final int MAX_ZSTD_ENCODE_SIZE = 1024 * 1024 * 32;
    private static final Set<String> COMPRESSIBLE_TYPES = Set.of(
            "application/json",
            "application/yaml",
            "text/css",
            "application/javascript",
            "text/javascript",
            "image/svg+xml",
            "text/plain"
    );

    @Override
    public boolean shouldCompress(HttpResponse response) {
        String rawType = response.headers().get(HttpHeaderNames.CONTENT_TYPE);
        if (rawType == null || rawType.isBlank()) {
            return false;
        }
        int semi = rawType.indexOf(';');
        String mime = (semi >= 0 ? rawType.substring(0, semi) : rawType).trim().toLowerCase(Locale.ROOT);
        if (!COMPRESSIBLE_TYPES.contains(mime)) {
            return false;
        }
        long len = HttpUtil.getContentLength(response, -1L);
        return len < 0 || len >= MIN_COMPRESS_BYTES;
    }

    @Override
    public int getMaxZstdEncodeSize() {
        return MAX_ZSTD_ENCODE_SIZE;
    }
}
