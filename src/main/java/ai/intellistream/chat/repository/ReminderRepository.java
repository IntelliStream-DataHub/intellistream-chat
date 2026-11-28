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

import ai.intellistream.chat.domain.Reminder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;


public interface ReminderRepository extends JpaRepository<Reminder, Long> {

    /**
     * Reminders ready to fire — joins channel/creator/target up front so the scheduler can
     * call {@code post} after the read transaction closes (open-in-view is off).
     */
    @Query("""
            select r from Reminder r
              left join fetch r.channel
              left join fetch r.creator
              left join fetch r.target
             where r.firedAt is null
               and r.fireAt <= :now
             order by r.fireAt asc
            """)
    List<Reminder> findDue(@Param("now") Instant now);

    /** Bounded id-only query for the scheduler loop (avoids eager joins that are discarded). */
    @Query("select r.id from Reminder r where r.firedAt is null and r.fireAt <= :now order by r.fireAt asc")
    List<Long> findDueIds(@Param("now") Instant now, org.springframework.data.domain.Pageable pageable);

    /** Single-query fetch with all associations for {@code ReminderScheduler.fireOne}. */
    @Query("""
            select r from Reminder r
              left join fetch r.channel
              left join fetch r.creator
              left join fetch r.target
             where r.id = :id
            """)
    java.util.Optional<Reminder> findByIdWithAssociations(@Param("id") Long id);
}
