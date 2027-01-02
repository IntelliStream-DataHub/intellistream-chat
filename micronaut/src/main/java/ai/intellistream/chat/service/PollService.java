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

import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.Poll;
import ai.intellistream.chat.domain.PollOption;
import ai.intellistream.chat.domain.PollVote;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.PollOptionRepository;
import ai.intellistream.chat.repository.PollRepository;
import ai.intellistream.chat.repository.PollVoteRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.web.dto.PollDto;
import io.micronaut.transaction.annotation.ReadOnly;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Singleton
public class PollService {

    public static final int MAX_OPTIONS = 10;
    public static final int MAX_QUESTION_LENGTH = 500;
    public static final int MAX_LABEL_LENGTH = 200;

    private final PollRepository pollRepo;
    private final PollOptionRepository optionRepo;
    private final PollVoteRepository voteRepo;

    public PollService(PollRepository pollRepo,
                       PollOptionRepository optionRepo,
                       PollVoteRepository voteRepo) {
        this.pollRepo = pollRepo;
        this.optionRepo = optionRepo;
        this.voteRepo = voteRepo;
    }

    @Transactional
    public Poll create(Message message, String question, List<String> labels) {
        var trimmedQuestion = validateQuestion(question);
        var cleaned = normaliseLabels(labels);
        var poll = pollRepo.save(Poll.createNew(message.tenantId(), message.id(), trimmedQuestion));
        for (int i = 0; i < cleaned.size(); i++) {
            optionRepo.save(PollOption.createNew(poll.id(), i, cleaned.get(i)));
        }
        return poll;
    }

    @Transactional
    public Poll update(Message message, String question, List<String> labels) {
        var poll = pollRepo.findByMessageIdForUpdate(message.id())
                .orElseThrow(() -> new IllegalArgumentException("That message is not a poll."));
        var trimmedQuestion = validateQuestion(question);
        var cleaned = normaliseLabels(labels);

        var current = optionRepo.findByPollIdOrderByPositionAsc(poll.id()).stream()
                .map(PollOption::label)
                .toList();
        boolean optionsChanged = !current.equals(cleaned);
        if (optionsChanged && voteRepo.countByPollId(poll.id()) > 0) {
            throw new PublicBadRequestException(
                    "People have already voted, so the options can't be changed — their votes were "
                            + "cast on the current ones. You can still edit the question. To ask something "
                            + "different, post a new poll.");
        }
        pollRepo.updateQuestion(poll.id(), trimmedQuestion);
        if (optionsChanged) {
            optionRepo.deleteByPollId(poll.id());
            for (int i = 0; i < cleaned.size(); i++) {
                optionRepo.save(PollOption.createNew(poll.id(), i, cleaned.get(i)));
            }
        }
        return pollRepo.findById(poll.id()).orElseThrow();
    }

    @Transactional
    public PollDto castVote(Long pollId, Long optionId, User voter) {
        var poll = pollRepo.findByIdAndTenantIdForUpdate(pollId, voter.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("Poll not found: " + pollId));
        var options = optionRepo.findByPollIdOrderByPositionAsc(pollId);
        var option = options.stream()
                .filter(o -> optionId.equals(o.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Option not in this poll"));

        var existing = voteRepo.findByPollIdAndVoterId(pollId, voter.id());
        if (existing.isPresent() && option.id().equals(existing.get().optionId())) {
            return toDto(poll, options, voter);
        }
        if (existing.isPresent()) {
            voteRepo.deleteByPollIdAndVoterId(pollId, voter.id());
        }
        voteRepo.insertVoteIgnore(poll.id(), option.id(), voter.id(), Instant.now());
        return toDto(poll, options, voter);
    }

    @Transactional
    public PollDto removeVote(Long pollId, User voter) {
        var poll = pollRepo.findByIdAndTenantId(pollId, voter.tenantId())
                .orElseThrow(() -> new ResourceNotFoundException("Poll not found: " + pollId));
        var options = optionRepo.findByPollIdOrderByPositionAsc(pollId);
        voteRepo.deleteByPollIdAndVoterId(pollId, voter.id());
        return toDto(poll, options, voter);
    }

    @ReadOnly
    public @Nullable PollDto pollFor(long messageId, User viewer) {
        return pollRepo.findByMessageId(messageId)
                .map(p -> toDto(p, optionRepo.findByPollIdOrderByPositionAsc(p.id()), viewer))
                .orElse(null);
    }

    @ReadOnly
    public Map<Long, PollDto> pollsForMessages(Collection<Long> messageIds, User viewer) {
        if (messageIds == null || messageIds.isEmpty()) return Map.of();
        var polls = pollRepo.findByMessageIdIn(messageIds);
        if (polls.isEmpty()) return Map.of();
        var pollIds = polls.stream().map(Poll::id).toList();

        var optionsByPoll = new HashMap<Long, List<PollOption>>();
        for (var opt : optionRepo.findByPollIdInOrderByPositionAsc(pollIds)) {
            optionsByPoll.computeIfAbsent(opt.pollId(), k -> new ArrayList<>()).add(opt);
        }
        var optionCounts = new HashMap<Long, Integer>();
        for (var row : voteRepo.tallyByPollIds(pollIds)) {
            optionCounts.put(row.id(), (int) Math.min(Integer.MAX_VALUE, row.count()));
        }
        var myVotes = new HashMap<Long, Long>();
        if (viewer.id() != null) {
            for (PollVote v : voteRepo.findByPollIdInAndVoterId(pollIds, viewer.id())) {
                myVotes.put(v.pollId(), v.optionId());
            }
        }
        var out = new HashMap<Long, PollDto>(polls.size());
        for (var p : polls) {
            out.put(p.messageId(), buildDto(p,
                    optionsByPoll.getOrDefault(p.id(), List.of()),
                    optionCounts,
                    myVotes.get(p.id())));
        }
        return out;
    }

    private PollDto toDto(Poll poll, List<PollOption> options, User viewer) {
        var counts = new HashMap<Long, Integer>();
        for (var row : voteRepo.tallyByPollId(poll.id())) {
            counts.put(row.id(), (int) Math.min(Integer.MAX_VALUE, row.count()));
        }
        Long myVote = viewer.id() == null ? null
                : voteRepo.findByPollIdAndVoterId(poll.id(), viewer.id()).map(PollVote::optionId).orElse(null);
        return buildDto(poll, options, counts, myVote);
    }

    private static PollDto buildDto(Poll poll, List<PollOption> options,
                                    Map<Long, Integer> counts, @Nullable Long myVoteOptionId) {
        var dtoOptions = new ArrayList<PollDto.PollOptionDto>(options.size());
        int total = 0;
        for (PollOption o : options) {
            int count = counts.getOrDefault(o.id(), 0);
            total += count;
            dtoOptions.add(new PollDto.PollOptionDto(o.id(), o.position(), o.label(), count));
        }
        return new PollDto(poll.id(), poll.question(), dtoOptions, myVoteOptionId, total);
    }

    private static String validateQuestion(@Nullable String question) {
        var trimmed = question == null ? "" : question.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Poll question is required");
        }
        if (trimmed.length() > MAX_QUESTION_LENGTH) {
            throw new IllegalArgumentException("Poll question too long (max " + MAX_QUESTION_LENGTH + " chars)");
        }
        return trimmed;
    }

    private static List<String> normaliseLabels(@Nullable List<String> labels) {
        if (labels == null || labels.size() < 2) {
            throw new IllegalArgumentException("Poll needs at least 2 options");
        }
        if (labels.size() > MAX_OPTIONS) {
            throw new IllegalArgumentException("Poll can have at most " + MAX_OPTIONS + " options");
        }
        var out = new ArrayList<String>(labels.size());
        for (var raw : labels) {
            var label = raw == null ? "" : raw.trim();
            if (label.isEmpty()) throw new IllegalArgumentException("Poll option labels can't be empty");
            if (label.length() > MAX_LABEL_LENGTH) {
                throw new IllegalArgumentException("Poll option too long (max " + MAX_LABEL_LENGTH + " chars)");
            }
            out.add(label);
        }
        return out;
    }
}
