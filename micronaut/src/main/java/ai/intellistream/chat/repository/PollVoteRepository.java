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

import ai.intellistream.chat.domain.PollVote;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface PollVoteRepository extends CrudRepository<PollVote, Long> {

    Optional<PollVote> findByPollIdAndVoterId(Long pollId, Long voterId);

    List<PollVote> findByPollIdInAndVoterId(Collection<Long> pollIds, Long voterId);

    @Query("SELECT option_id AS id, COUNT(*) AS cnt FROM poll_votes WHERE poll_id = :pollId GROUP BY option_id")
    List<IdCountRow> tallyByPollId(Long pollId);

    @Query("SELECT option_id AS id, COUNT(*) AS cnt FROM poll_votes WHERE poll_id IN (:pollIds) GROUP BY option_id")
    List<IdCountRow> tallyByPollIds(Collection<Long> pollIds);

    long countByPollId(Long pollId);

    long deleteByPollIdAndVoterId(Long pollId, Long voterId);

    @Query("INSERT INTO poll_votes (poll_id, option_id, voter_id, voted_at) "
            + "VALUES (:pollId, :optionId, :voterId, :votedAt) "
            + "ON CONFLICT (poll_id, voter_id) DO NOTHING")
    void insertVoteIgnore(Long pollId, Long optionId, Long voterId, Instant votedAt);
}
