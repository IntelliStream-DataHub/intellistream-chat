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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface ChannelRepository extends CrudRepository<Channel, Long> {

    Optional<Channel> findBySlug(String slug);

    List<Channel> findByTypeOrderByNameAsc(ChannelType type);

    /**
     * Takes a full row-level {@code FOR UPDATE} lock on {@code channels} so concurrent message
     * {@code INSERT}s (which take {@code FOR KEY SHARE} on the referenced channel row) serialize
     * against channel destruction.
     */
    @Query("SELECT id FROM channels WHERE id = :id FOR UPDATE")
    Optional<Long> lockById(Long id);

    @Query("DELETE FROM channels WHERE id = :id")
    long deleteChannelById(Long id);
}
