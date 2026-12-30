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

import ai.intellistream.chat.attachments.AttachmentMedia;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.server.types.files.StreamedFile;
import io.micronaut.http.server.types.files.SystemFile;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Download-side helpers shared by channel and DM attachment endpoints, including inline-safety
 * enforcement, ETag / 304 conditional GETs, and HTTP {@code Range} (206 Partial Content) for
 * video seeking.
 */
public final class UploadParts {

    private UploadParts() {}

    public static MediaType parseMediaType(@Nullable String value) {
        try {
            return value == null || value.isBlank()
                    ? MediaType.APPLICATION_OCTET_STREAM_TYPE
                    : MediaType.of(value);
        } catch (Exception e) {
            return MediaType.APPLICATION_OCTET_STREAM_TYPE;
        }
    }

    public static boolean etagMatches(HttpRequest<?> request, String etag) {
        String inm = request.getHeaders().get(HttpHeaders.IF_NONE_MATCH);
        if (inm == null || inm.isBlank()) return false;
        if ("*".equals(inm.trim())) return true;
        for (String part : inm.split(",")) {
            String candidate = part.trim();
            if (candidate.startsWith("W/")) candidate = candidate.substring(2).trim();
            if (etag.equals(candidate)) return true;
        }
        return false;
    }

    private static boolean isSvg(@Nullable String servedType) {
        if (servedType == null) return false;
        int semi = servedType.indexOf(';');
        var bare = (semi >= 0 ? servedType.substring(0, semi) : servedType).strip();
        return bare.equalsIgnoreCase("image/svg+xml");
    }

    public static HttpResponse<?> fileResponse(HttpRequest<?> request, Path path,
                                               String filename, @Nullable String contentType,
                                               @Nullable String dispositionParam, @Nullable String etag)
            throws IOException {
        if (!Files.isRegularFile(path)) {
            return HttpResponse.notFound();
        }
        if (etag != null && !etag.isBlank() && etagMatches(request, etag)) {
            return HttpResponse.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, etag)
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600");
        }

        var served = AttachmentMedia.servedType(contentType, filename);
        var inlineSafe = AttachmentMedia.inlineSafe(served);
        var inline = "inline".equalsIgnoreCase(dispositionParam) && inlineSafe;
        var encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        var disposition = (inline ? "inline" : "attachment") + "; filename*=UTF-8''" + encoded;
        var keepType = inlineSafe || isSvg(served);
        var responseType = keepType ? parseMediaType(served) : MediaType.APPLICATION_OCTET_STREAM_TYPE;
        long totalLength = Files.size(path);

        String rangeHeader = request.getHeaders().get(HttpHeaders.RANGE);
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && !rangeHeader.contains(",") && totalLength > 0) {
            var parsed = parseSingleByteRange(rangeHeader.substring("bytes=".length()), totalLength);
            if (parsed == null) {
                return HttpResponse.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalLength);
            }
            long start = parsed[0];
            long end = parsed[1];
            long sliceLen = end - start + 1;
            long lastModified = Files.getLastModifiedTime(path).toMillis();
            var stream = new BoundedFileInputStream(path, start, sliceLen);
            var body = new StreamedFile(stream, responseType, lastModified, sliceLen);
            MutableHttpResponse<?> resp = HttpResponse.status(HttpStatus.PARTIAL_CONTENT)
                    .body(body)
                    .contentType(responseType)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalLength)
                    .header(HttpHeaders.CONTENT_LENGTH, Long.toString(sliceLen))
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                    .header("X-Content-Type-Options", "nosniff");
            if (etag != null && !etag.isBlank()) {
                resp.header(HttpHeaders.ETAG, etag);
            }
            return resp;
        }

        var systemFile = new SystemFile(path.toFile(), responseType);
        MutableHttpResponse<?> resp = HttpResponse.ok(systemFile)
                .contentType(responseType)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header("X-Content-Type-Options", "nosniff");
        if (etag != null && !etag.isBlank()) {
            resp.header(HttpHeaders.ETAG, etag);
        }
        return resp;
    }

    /** Parse a single {@code start-end}, {@code start-}, or {@code -suffix} byte range. */
    private static long @Nullable [] parseSingleByteRange(String spec, long totalLength) {
        String first = spec.split(",")[0].trim();
        int dash = first.indexOf('-');
        if (dash < 0) return null;
        String left = first.substring(0, dash).trim();
        String right = first.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (left.isEmpty()) {
                long suffix = Long.parseLong(right);
                if (suffix <= 0) return null;
                start = Math.max(0L, totalLength - suffix);
                end = totalLength - 1;
            } else {
                start = Long.parseLong(left);
                end = right.isEmpty() ? totalLength - 1 : Math.min(Long.parseLong(right), totalLength - 1);
            }
            if (start < 0 || start > end || start >= totalLength) return null;
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final class BoundedFileInputStream extends InputStream {
        private final RandomAccessFile raf;
        private long remaining;

        BoundedFileInputStream(Path path, long offset, long length) throws IOException {
            this.raf = new RandomAccessFile(path.toFile(), "r");
            try {
                this.raf.seek(offset);
            } catch (IOException e) {
                this.raf.close();
                throw e;
            }
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = raf.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = raf.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            raf.close();
        }
    }
}
