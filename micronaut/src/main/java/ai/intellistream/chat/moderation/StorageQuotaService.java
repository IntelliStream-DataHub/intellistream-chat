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

package ai.intellistream.chat.moderation;

import ai.intellistream.chat.attachments.AttachmentBytes;
import ai.intellistream.chat.attachments.AttachmentBytes.Allowance;
import ai.intellistream.chat.domain.AdminAudit;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.domain.UserStorage;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.repository.UserStorageRepository;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.StorageQuotaExceededException;
import ai.intellistream.chat.security.StorageUnavailableException;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.annotation.ReadOnly;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Per-tenant, per-account attachment quotas and volume free-space headroom enforcement.
 */
@Singleton
public class StorageQuotaService {

    private static final Logger log = LoggerFactory.getLogger(StorageQuotaService.class);
    private static final int MAX_TOP_USERS = 500;

    private final UserStorageRepository storage;
    private final UserRepository users;
    private final AuditService audit;
    private final SynchronousTransactionManager<Connection> txManager;
    private final long defaultQuotaBytes;
    private final long minFreeBytes;
    private final ConcurrentHashMap<Path, FileStore> fileStoreCache = new ConcurrentHashMap<>();

    public StorageQuotaService(UserStorageRepository storage,
                               UserRepository users,
                               AuditService audit,
                               SynchronousTransactionManager<Connection> txManager,
                               @Value("${ichat.attachments.user-quota-bytes:2147483648}") long defaultQuotaBytes,
                               @Value("${ichat.attachments.min-free-bytes:67108864}") long minFreeBytes) {
        this.storage = storage;
        this.users = users;
        this.audit = audit;
        this.txManager = txManager;
        this.defaultQuotaBytes = defaultQuotaBytes;
        this.minFreeBytes = minFreeBytes;
    }

    public long defaultQuotaBytes() {
        return defaultQuotaBytes;
    }

    @ReadOnly
    public Allowance allowanceFor(@Nullable User uploader, long declaredSize, long perUploadCapBytes) {
        if (perUploadCapBytes < 0 || uploader == null || uploader.id() == null) {
            return Allowance.UNMETERED;
        }
        var row = storage.findByUserId(uploader.id());
        var used = row.map(UserStorage::bytesUsed).orElse(0L);
        var quota = row.map(UserStorage::quotaBytes).orElse(null);
        var effective = quota == null ? defaultQuotaBytes : quota;
        if (effective < 0) {
            return Allowance.UNMETERED;
        }
        var allowance = new Allowance(effective, used);
        var remaining = allowance.remaining();
        if (remaining <= 0 || (declaredSize > 0 && declaredSize > remaining)) {
            throw new StorageQuotaExceededException(effective, used);
        }
        return allowance;
    }

    @Transactional
    public void recordUpload(@Nullable User uploader, long bytes) {
        if (uploader == null || uploader.id() == null || uploader.tenantId() == null || bytes <= 0) return;
        storage.addBytes(uploader.tenantId(), uploader.id(), bytes, Instant.now());
    }

    @Transactional
    public void release(long userId, long bytes) {
        if (bytes <= 0) return;
        storage.releaseBytes(userId, bytes, Instant.now());
    }

    @Transactional
    public void release(@Nullable User owner, long bytes) {
        if (owner == null || owner.id() == null) return;
        release(owner.id(), bytes);
    }

    @Transactional
    public void releaseAll(@Nullable Map<Long, Long> bytesByUserId) {
        if (bytesByUserId == null || bytesByUserId.isEmpty()) return;
        Instant now = Instant.now();
        // Ascending user-id order prevents deadlocks across concurrent channel/message deletes.
        bytesByUserId.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getValue() != null && e.getValue() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> storage.releaseBytes(e.getKey(), e.getValue(), now));
    }

    public void requireHeadroom(@Nullable Path attachmentsDir) {
        if (minFreeBytes <= 0) return;
        var usable = cachedUsableSpaceBytes(attachmentsDir);
        if (usable < 0 || usable >= minFreeBytes) return;
        log.error("Refusing uploads: only {} bytes free at {}, below the {}-byte floor "
                        + "(ichat.attachments.min-free-bytes).",
                usable, attachmentsDir, minFreeBytes);
        throw new StorageUnavailableException("The server is low on storage space. Please try again later.");
    }

    private long cachedUsableSpaceBytes(@Nullable Path dir) {
        if (dir == null) return -1L;
        var normalized = dir.toAbsolutePath().normalize();
        var store = fileStoreCache.get(normalized);
        if (store != null) {
            try {
                return store.getUsableSpace();
            } catch (IOException e) {
                fileStoreCache.remove(normalized, store);
            }
        }
        try {
            var resolved = Files.getFileStore(normalized);
            fileStoreCache.put(normalized, resolved);
            return resolved.getUsableSpace();
        } catch (IOException e) {
            return AttachmentBytes.usableSpaceBytes(dir);
        }
    }

    public record Usage(Long userId, @Nullable String username, @Nullable String displayName,
                        long bytesUsed, @Nullable Long quotaBytes, long effectiveQuotaBytes) {

        public int percentUsed() {
            if (effectiveQuotaBytes <= 0) return 0;
            return (int) Math.min(100L, (bytesUsed * 100L) / effectiveQuotaBytes);
        }
    }

    @ReadOnly
    public long totalBytesUsed(long tenantId) {
        return storage.totalBytesUsed(tenantId);
    }

    @ReadOnly
    public Usage usageFor(User user) {
        var row = storage.findByUserId(user.id());
        var quota = row.map(UserStorage::quotaBytes).orElse(null);
        return new Usage(user.id(), user.username(), user.displayName(),
                row.map(UserStorage::bytesUsed).orElse(0L),
                quota, quota == null ? defaultQuotaBytes : quota);
    }

    @ReadOnly
    public Map<Long, Usage> usageForAll(long tenantId, @Nullable Collection<User> userList) {
        if (userList == null || userList.isEmpty()) return Map.of();
        var scoped = userList.stream()
                .filter(u -> u != null && Objects.equals(u.tenantId(), tenantId))
                .toList();
        return usageForAll(scoped);
    }

    @ReadOnly
    public Map<Long, Usage> usageForAll(@Nullable Collection<User> userList) {
        if (userList == null || userList.isEmpty()) return Map.of();
        var ids = userList.stream().map(User::id).toList();
        var rowsById = new HashMap<Long, UserStorage>();
        for (var row : storage.findByUserIdIn(ids)) {
            rowsById.put(row.userId(), row);
        }
        var out = new HashMap<Long, Usage>(userList.size());
        for (var u : userList) {
            var row = rowsById.get(u.id());
            Long quota = row == null ? null : row.quotaBytes();
            long used = row == null ? 0L : row.bytesUsed();
            out.put(u.id(), new Usage(u.id(), u.username(), u.displayName(),
                    used, quota, quota == null ? defaultQuotaBytes : quota));
        }
        return out;
    }

    @ReadOnly
    public List<Usage> topUsers(long tenantId, int limit) {
        var rows = storage.findTopUsers(tenantId, Math.clamp(limit, 1, MAX_TOP_USERS));
        if (rows.isEmpty()) return List.of();
        var ids = rows.stream().map(UserStorage::userId).toList();
        var byId = users.findByTenantIdAndIdIn(tenantId, ids).stream()
                .collect(Collectors.toMap(User::id, Function.identity()));
        return rows.stream()
                .map(row -> {
                    var user = byId.get(row.userId());
                    return new Usage(row.userId(),
                            user == null ? null : user.username(),
                            user == null ? null : user.displayName(),
                            row.bytesUsed(), row.quotaBytes(),
                            row.quotaBytes() == null ? defaultQuotaBytes : row.quotaBytes());
                })
                .toList();
    }

    public void setQuota(User actor, User target, @Nullable Long quotaBytes) {
        if (!Objects.equals(actor.tenantId(), target.tenantId())) {
            throw new ResourceNotFoundException("User not found");
        }
        var normalised = quotaBytes == null ? null : (quotaBytes < 0 ? -1L : quotaBytes);
        String detail = txManager.executeWrite(status -> {
            var previous = storage.findByUserId(target.id()).map(UserStorage::quotaBytes).orElse(null);
            storage.upsertQuota(target.tenantId(), target.id(), normalised, Instant.now());
            return "quota " + describe(previous) + " -> " + describe(normalised);
        });
        // Run AuditService (REQUIRES_NEW) strictly after executeWrite returns so the outer JDBC
        // connection is already back in Hikari and rolled-back writes are never audited.
        audit.recordOnUser(actor, AdminAudit.QUOTA_SET, target, detail);
    }

    private String describe(@Nullable Long quota) {
        if (quota == null) return "default(" + defaultQuotaBytes + ")";
        return quota < 0 ? "unlimited" : quota + " bytes";
    }
}
