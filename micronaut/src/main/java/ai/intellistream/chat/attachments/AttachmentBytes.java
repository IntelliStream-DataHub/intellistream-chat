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

package ai.intellistream.chat.attachments;

import ai.intellistream.chat.security.StorageQuotaExceededException;
import ai.intellistream.chat.security.StorageUnavailableException;
import ai.intellistream.chat.security.UploadTooLargeException;
import org.apache.tika.Tika;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * Shared low-level byte handling for attachment uploads (channel + DM): size-capping,
 * per-account allowance enforcement, Tika MIME sniffing, and safe on-disk streaming.
 */
public final class AttachmentBytes {

    private static final Logger log = LoggerFactory.getLogger(AttachmentBytes.class);

    public static final long DEFAULT_MAX_BYTES = 50L * 1024 * 1024; // 50 MiB
    public static final long NO_PER_FILE_CAP = Long.MAX_VALUE;
    public static final long UNLIMITED = -1L;

    private static final long NEAR_EMPTY_BYTES = 1024 * 1024; // 1 MiB
    private static final Tika TIKA = new Tika();

    public record Allowance(long quotaBytes, long usedBytes) {

        public static final Allowance UNMETERED = new Allowance(AttachmentBytes.UNLIMITED, 0L);

        public boolean unmetered() {
            return quotaBytes < 0;
        }

        public long remaining() {
            return unmetered() ? Long.MAX_VALUE : Math.max(0L, quotaBytes - usedBytes);
        }
    }

    private AttachmentBytes() {}

    public static String sniffContentType(BufferedInputStream in, String declared) throws IOException {
        return sniffContentType(in, declared, null);
    }

    public static String sniffContentType(BufferedInputStream in, String declared,
                                          @Nullable String filenameHint) throws IOException {
        in.mark(64 * 1024);
        try {
            var metadata = new Metadata();
            if (filenameHint != null && !filenameHint.isBlank()) {
                metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filenameHint);
            }
            var sniffed = TIKA.detect(in, metadata);
            if (sniffed == null || sniffed.isBlank()) return declared;
            return sniffed.equalsIgnoreCase(declared) ? declared : sniffed;
        } finally {
            in.reset();
        }
    }

    public static long streamToFile(InputStream in, Path target, long maxBytes) throws IOException {
        return streamToFile(in, target, maxBytes, Allowance.UNMETERED);
    }

    public static long streamToFile(InputStream in, Path target, long maxBytes, Allowance allowance)
            throws IOException {
        var buffer = new byte[64 * 1024];
        var remaining = allowance.remaining();
        long total = 0;
        try (in;
             OutputStream out = Files.newOutputStream(target,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (maxBytes >= 0 && total > maxBytes) {
                    throw new UploadTooLargeException(maxBytes);
                }
                if (total > remaining) {
                    throw new StorageQuotaExceededException(allowance.quotaBytes(), allowance.usedBytes());
                }
                out.write(buffer, 0, n);
            }
        } catch (IOException e) {
            deleteQuietly(target);
            if (isOutOfSpace(e) || nearlyEmpty(target)) {
                var usable = usableSpaceBytes(target.getParent());
                log.error("Attachment write failed: no space left on the attachments volume at {} "
                                + "({} bytes usable). Every upload will fail until space is freed.",
                        target.getParent(), usable, e);
                throw new StorageUnavailableException(
                        "The server is out of storage space. Please try again later.", e);
            }
            throw e;
        } catch (RuntimeException e) {
            deleteQuietly(target);
            throw e;
        }
        return total;
    }

    public static boolean isOutOfSpace(Throwable error) {
        for (var t = error; t != null && t != t.getCause(); t = t.getCause()) {
            var message = t.getMessage();
            if (message == null) continue;
            var lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("no space left on device")
                    || lower.contains("disk quota exceeded")
                    || lower.contains("not enough space")
                    || lower.contains("insufficient disk space")) {
                return true;
            }
        }
        return false;
    }

    public static long usableSpaceBytes(@Nullable Path path) {
        if (path == null) return -1L;
        try {
            return Files.getFileStore(path).getUsableSpace();
        } catch (IOException | RuntimeException e) {
            return -1L;
        }
    }

    private static boolean nearlyEmpty(@Nullable Path target) {
        var usable = usableSpaceBytes(target == null ? null : target.getParent());
        return usable >= 0 && usable < NEAR_EMPTY_BYTES;
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not remove partial upload {} — it is now an orphan on disk", file, e);
        }
    }
}
