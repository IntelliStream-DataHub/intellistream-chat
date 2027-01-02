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

import ai.intellistream.chat.attachments.AttachmentBytes;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.StorageQuotaService;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.UploadTooLargeException;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Singleton
public class AvatarService {

    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final int MAX_DIMENSION = 256;
    private static final int MAX_INPUT_DIMENSION = 8192;
    private static final long MAX_INPUT_PIXELS = 25_000_000L;
    private static final Set<String> ALLOWED_TYPES = Set.of(
            "image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif");
    private static final Set<String> RESIZABLE_TYPES = Set.of("image/png", "image/jpeg", "image/jpg");

    private final UserRepository userRepository;
    private final StorageQuotaService quotas;
    private final SynchronousTransactionManager<Connection> txManager;
    private final Path storageRoot;

    public AvatarService(UserRepository userRepository,
                         StorageQuotaService quotas,
                         SynchronousTransactionManager<Connection> txManager,
                         @Value("${ichat.avatars.dir:./data/avatars}") String storageDir) {
        this.userRepository = userRepository;
        this.quotas = quotas;
        this.txManager = txManager;
        this.storageRoot = Path.of(storageDir).toAbsolutePath().normalize();
    }

    @PostConstruct
    void ensureStorage() throws IOException {
        Files.createDirectories(storageRoot);
    }

    public Path storageRoot() {
        return storageRoot;
    }

    public User upload(User user, @Nullable String declaredContentType, InputStream in) throws IOException {
        try (in) {
            var declared = (declaredContentType == null || declaredContentType.isBlank())
                    ? "application/octet-stream" : declaredContentType.toLowerCase(Locale.ROOT);
            var buffered = new BufferedInputStream(in, 64 * 1024);
            var resolvedType = AttachmentBytes.sniffContentType(buffered, declared);
            if (!ALLOWED_TYPES.contains(resolvedType)) {
                throw new IllegalArgumentException("Avatar must be a PNG, JPEG, WEBP, or GIF image");
            }
            quotas.requireHeadroom(storageRoot);

            var rawBytes = readAllCapped(buffered, MAX_BYTES);
            var storedBytes = maybeResize(rawBytes, resolvedType);

            var newKey = user.tenantId() + "/" + UUID.randomUUID();
            var target = storageRoot.resolve(newKey).normalize();
            if (!target.startsWith(storageRoot)) {
                throw new IllegalStateException("Avatar path escaped storage root");
            }
            Files.createDirectories(target.getParent());
            AttachmentBytes.streamToFile(new ByteArrayInputStream(storedBytes), target, MAX_BYTES);

            try {
                return txManager.executeWrite(status -> {
                    TxCallbacks.afterRollback(status, () -> deleteQuietly(target));
                    var managed = userRepository.findById(user.id())
                            .orElseThrow(() -> new IllegalStateException("User missing: " + user.id()));
                    var previousKey = managed.avatarStorageKey();
                    userRepository.updateAvatar(managed.id(), newKey, resolvedType, Instant.now());
                    if (previousKey != null && !previousKey.isBlank()) {
                        TxCallbacks.afterCommit(status, () -> deleteStoredKeyQuietly(previousKey));
                    }
                    return userRepository.findById(managed.id()).orElseThrow();
                });
            } catch (RuntimeException e) {
                deleteQuietly(target);
                throw e;
            }
        }
    }

    public User clear(User user) {
        return txManager.executeWrite(status -> {
            var managed = userRepository.findById(user.id())
                    .orElseThrow(() -> new IllegalStateException("User missing: " + user.id()));
            var previousKey = managed.avatarStorageKey();
            userRepository.updateAvatar(managed.id(), null, null, null);
            if (previousKey != null && !previousKey.isBlank()) {
                TxCallbacks.afterCommit(status, () -> deleteStoredKeyQuietly(previousKey));
            }
            return userRepository.findById(managed.id()).orElseThrow();
        });
    }

    public @Nullable Path resolve(User user) {
        var key = user.avatarStorageKey();
        if (key == null) return null;
        var p = storageRoot.resolve(key).normalize();
        if (!p.startsWith(storageRoot)) {
            throw new IllegalStateException("Avatar path escaped storage root");
        }
        return p;
    }

    private static byte[] readAllCapped(InputStream in, long cap) throws IOException {
        var out = new ByteArrayOutputStream();
        var buf = new byte[8 * 1024];
        long total = 0;
        try (in) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > cap) {
                    throw new UploadTooLargeException(cap);
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static byte[] maybeResize(byte[] original, String contentType) {
        if (!RESIZABLE_TYPES.contains(contentType)) return original;
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(original))) {
            if (iis == null) return original;
            var readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return original;
            ImageReader reader = readers.next();
            BufferedImage src;
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0) return original;
                if (w > MAX_INPUT_DIMENSION || h > MAX_INPUT_DIMENSION
                        || (long) w * (long) h > MAX_INPUT_PIXELS) {
                    throw new IllegalArgumentException(
                            "Avatar dimensions exceed the maximum allowed size ("
                                    + MAX_INPUT_DIMENSION + "x" + MAX_INPUT_DIMENSION + ")");
                }
                if (w <= MAX_DIMENSION && h <= MAX_DIMENSION) return original;
                src = reader.read(0);
            } finally {
                reader.dispose();
            }
            if (src == null) return original;
            int w = src.getWidth(), h = src.getHeight();
            if (w <= MAX_DIMENSION && h <= MAX_DIMENSION) return original;

            double scale = Math.min((double) MAX_DIMENSION / w, (double) MAX_DIMENSION / h);
            int newW = Math.max(1, (int) Math.round(w * scale));
            int newH = Math.max(1, (int) Math.round(h * scale));

            int outType = "image/png".equals(contentType)
                    ? BufferedImage.TYPE_INT_ARGB
                    : BufferedImage.TYPE_INT_RGB;
            var dst = new BufferedImage(newW, newH, outType);
            Graphics2D g = dst.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setComposite(AlphaComposite.Src);
                g.drawImage(src, 0, 0, newW, newH, null);
            } finally {
                g.dispose();
            }

            var out = new ByteArrayOutputStream();
            String formatName = "image/png".equals(contentType) ? "png" : "jpeg";
            if (!ImageIO.write(dst, formatName, out)) {
                return original;
            }
            return out.toByteArray();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            return original;
        }
    }

    private void deleteStoredKeyQuietly(String key) {
        if (key == null || key.isBlank()) return;
        var p = storageRoot.resolve(key).normalize();
        if (!p.startsWith(storageRoot) || p.equals(storageRoot)) return;
        deleteQuietly(p);
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // orphan sweep reconciles later
        }
    }
}
