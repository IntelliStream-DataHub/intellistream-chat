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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Poll;
import ai.intellistream.chat.repository.MessageRepository;
import ai.intellistream.chat.repository.PollRepository;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.web.dto.CastVoteRequest;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.web.dto.PollDto;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import jakarta.validation.Valid;

import java.time.Duration;

@Controller("/api/polls")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class PollRestController {

    private final PollService pollService;
    private final PollRepository pollRepository;
    private final MessageRepository messageRepository;
    private final ChannelService channelService;
    private final CurrentUser currentUser;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;

    public PollRestController(PollService pollService,
                              PollRepository pollRepository,
                              MessageRepository messageRepository,
                              ChannelService channelService,
                              CurrentUser currentUser,
                              WsHub wsHub,
                              RateLimiter rateLimiter) {
        this.pollService = pollService;
        this.pollRepository = pollRepository;
        this.messageRepository = messageRepository;
        this.channelService = channelService;
        this.currentUser = currentUser;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
    }

    @Get("/{pollId}")
    public PollDto get(@PathVariable Long pollId, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var loaded = loadPollWithChannel(me.tenantId(), pollId);
        channelService.requireMember(loaded.channel(), me);
        var dto = pollService.pollFor(loaded.poll().messageId(), me);
        if (dto == null) throw new ResourceNotFoundException("Poll not found: " + pollId);
        return dto;
    }

    @Post("/{pollId}/vote")
    public PollDto castVote(@PathVariable Long pollId,
                            @Body @Valid CastVoteRequest body,
                            Authentication auth,
                            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "poll-vote", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("vote rate exceeded");
        }
        var loaded = loadPollWithChannel(me.tenantId(), pollId);
        channelService.requireWriteAccess(loaded.channel(), me);
        var dto = pollService.castVote(pollId, body.optionId(), me);
        wsHub.broadcast("/topic/channels/" + loaded.channel().id(),
                MessageEvent.pollVote(loaded.poll().messageId(), loaded.channel().id(), dto));
        return dto;
    }

    @Delete("/{pollId}/vote")
    public PollDto removeVote(@PathVariable Long pollId, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "poll-vote", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("vote rate exceeded");
        }
        var loaded = loadPollWithChannel(me.tenantId(), pollId);
        channelService.requireWriteAccess(loaded.channel(), me);
        var dto = pollService.removeVote(pollId, me);
        wsHub.broadcast("/topic/channels/" + loaded.channel().id(),
                MessageEvent.pollVote(loaded.poll().messageId(), loaded.channel().id(), dto));
        return dto;
    }

    private record LoadedPoll(Poll poll, Channel channel) {}

    private LoadedPoll loadPollWithChannel(long tenantId, Long pollId) {
        var poll = pollRepository.findByIdAndTenantId(pollId, tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Poll not found: " + pollId));
        var msg = messageRepository.findLiveByIdAndTenantId(poll.messageId(), tenantId)
                .orElseThrow(() -> new ResourceNotFoundException("Poll not found: " + pollId));
        return new LoadedPoll(poll, channelService.requireById(tenantId, msg.channelId()));
    }
}
