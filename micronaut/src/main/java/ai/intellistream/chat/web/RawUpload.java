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

package ai.intellistream.chat.web;

import io.micronaut.http.HttpHeaders;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.body.ByteBody;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Raw request-body file upload with percent-encoded {@code X-Upload-*} headers, streamed directly
 * from Micronaut 5's {@link ServerHttpRequest#byteBody()} without buffering or multipart scanning.
 */
public record RawUpload(@Nullable String filename, @Nullable String contentType,
                        @Nullable String caption, long declaredLength, InputStream body)
        implements AutoCloseable {

    @Override
    public void close() throws java.io.IOException {
        if (body != null) {
            body.close();
        }
    }

    public static final String FILENAME_HEADER = "X-Upload-Filename";
    public static final String CAPTION_HEADER = "X-Upload-Caption";
    private static final int MAX_CAPTION_CHARS = 8192;

    public static RawUpload from(ServerHttpRequest<?> request, boolean filenameRequired) {
        return from(request, request.byteBody(), filenameRequired);
    }

    public static RawUpload from(ServerHttpRequest<?> request, ByteBody byteBody, boolean filenameRequired) {
        var rawFilename = request.getHeaders().get(FILENAME_HEADER);
        if ((rawFilename == null || rawFilename.isBlank()) && filenameRequired) {
            throw new IllegalArgumentException(
                    "Missing " + FILENAME_HEADER + " header; send the file as the request body");
        }
        var rawCaption = request.getHeaders().get(CAPTION_HEADER);
        if (rawCaption != null && rawCaption.length() > MAX_CAPTION_CHARS) {
            throw new IllegalArgumentException("Caption too long");
        }
        var contentType = request.getHeaders().get(HttpHeaders.CONTENT_TYPE);
        if (contentType != null) {
            var lower = contentType.toLowerCase(Locale.ROOT);
            if (lower.startsWith("multipart/") || lower.startsWith("application/x-www-form-urlencoded")) {
                throw new IllegalArgumentException(
                        "Send the file as the raw request body, not as " + contentType);
            }
        }
        long declared = byteBody.expectedLength().orElseGet(() -> {
            String cl = request.getHeaders().get(HttpHeaders.CONTENT_LENGTH);
            if (cl == null || cl.isBlank()) return -1L;
            try {
                return Long.parseLong(cl.trim());
            } catch (NumberFormatException e) {
                return -1L;
            }
        });
        return new RawUpload(
                decode(rawFilename),
                contentType,
                decode(rawCaption),
                declared,
                byteBody.toInputStream());
    }

    static @Nullable String decode(@Nullable String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? null : "";
        }
        if (value.indexOf('%') < 0) {
            return value;
        }
        var out = new ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            out.write(c & 0xFF);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
