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

package ai.intellistream.chat.domain;

import io.micronaut.data.annotation.GeneratedValue;
import io.micronaut.data.annotation.Id;
import io.micronaut.data.annotation.MappedEntity;
import io.micronaut.data.annotation.MappedProperty;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@MappedEntity("admin_audit")
public record AdminAudit(
        @Id @GeneratedValue(GeneratedValue.Type.IDENTITY) @Nullable Long id,
        @MappedProperty("tenant_id") Long tenantId,
        @MappedProperty("actor_id") @Nullable Long actorId,
        String action,
        @MappedProperty("target_user") @Nullable Long targetUser,
        @MappedProperty("target_ref") @Nullable String targetRef,
        @Nullable String detail,
        @MappedProperty("created_at") Instant createdAt
) {

    public static final String SUSPEND = "user.suspend";
    public static final String UNSUSPEND = "user.unsuspend";
    public static final String REVOKE_CREDENTIALS = "user.credentials.revoke";
    public static final String PURGE_MESSAGES = "user.messages.purge";
    public static final String RESTORE_MESSAGES = "user.messages.restore";
    public static final String DELETE_MESSAGE = "message.delete";
    public static final String QUOTA_SET = "user.quota.set";
    public static final String RETENTION_PURGE = "system.retention.purge";

    public static AdminAudit createNew(Long tenantId, @Nullable Long actorId, String action,
                                       @Nullable Long targetUser, @Nullable String targetRef,
                                       @Nullable String detail) {
        return new AdminAudit(null, tenantId, actorId, action, targetUser, targetRef, detail, Instant.now());
    }
}
