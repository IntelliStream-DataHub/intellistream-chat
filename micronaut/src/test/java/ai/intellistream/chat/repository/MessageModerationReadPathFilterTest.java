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

package ai.intellistream.chat.repository;

import io.micronaut.data.annotation.Query;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guard: every read query declared on {@link MessageRepository} must filter {@code deleted_at IS NULL}
 * unless explicitly exempted for row-locking, soft-deletion, or hard-deletion paths.
 *
 * <p>Note: inherited {@code CrudRepository.findById}/{@code findAll} are not declared on
 * {@code MessageRepository} and do not filter soft-deleted rows — callers on read paths must use
 * {@link MessageRepository#findLiveById} or {@link MessageRepository#findByIdForUpdate}.
 */
class MessageModerationReadPathFilterTest {

    private static final Set<String> EXEMPT = Set.of(
            "lockIdsByChannel",
            "lockReplyIdsByParentId",
            "findByIdIncludingDeleted",
            "findByIdAndTenantIdIncludingDeleted",
            "findDeletedIdsByAuthorAfter",
            "softDelete",
            "softDeleteByIds",
            "restoreByIds",
            "findPurgeableIds",
            "lockCandidatesAndReplies",
            "deleteByIdIn"
    );

    @Test
    void everyDeclaredMessageReadQueryFiltersOutSoftDeletedRows() {
        for (Method m : MessageRepository.class.getDeclaredMethods()) {
            if (EXEMPT.contains(m.getName()) || m.isSynthetic()) {
                continue;
            }
            Query q = m.getAnnotation(Query.class);
            assertThat(q)
                    .as("MessageRepository.%s must declare @Query filtering deleted_at IS NULL (or be explicitly exempted)", m.getName())
                    .isNotNull();
            assertThat(q.value().toLowerCase())
                    .as("MessageRepository.%s must filter deleted_at IS NULL", m.getName())
                    .contains("deleted_at is null");
        }
    }
}
