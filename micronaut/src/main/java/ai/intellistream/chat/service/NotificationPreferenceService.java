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

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelMember;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMember;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelMemberRepository;
import ai.intellistream.chat.repository.ConversationMemberRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.web.dto.EmailNotifyDto;
import io.micronaut.context.annotation.Value;
import io.micronaut.transaction.annotation.ReadOnly;
import io.micronaut.transaction.annotation.Transactional;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reads and writes account-wide and per-room notification levels and unread-email preferences.
 */
@Singleton
public class NotificationPreferenceService {

    private final ChannelMemberRepository memberRepository;
    private final ConversationMemberRepository conversationMemberRepository;
    private final UserRepository userRepository;
    private final boolean mailEnabled;
    private final int defaultUnreadDelayMinutes;
    private final int defaultRepeatDelayMinutes;

    public NotificationPreferenceService(
            ChannelMemberRepository memberRepository,
            ConversationMemberRepository conversationMemberRepository,
            UserRepository userRepository,
            @Value("${ichat.mail.enabled:false}") boolean mailEnabled,
            @Value("${ichat.mail.default-unread-delay-minutes:15}") int defaultUnreadDelayMinutes,
            @Value("${ichat.mail.default-repeat-delay-minutes:120}") int defaultRepeatDelayMinutes) {
        this.memberRepository = memberRepository;
        this.conversationMemberRepository = conversationMemberRepository;
        this.userRepository = userRepository;
        this.mailEnabled = mailEnabled;
        this.defaultUnreadDelayMinutes = Math.max(1, defaultUnreadDelayMinutes);
        this.defaultRepeatDelayMinutes = Math.max(1, defaultRepeatDelayMinutes);
    }

    public NotificationLevel accountDefault(User user) {
        var stored = user.notifyDefault();
        return stored == null ? NotificationLevel.ACCOUNT_FALLBACK : stored;
    }

    public NotificationLevel accountDmDefault(User user) {
        var stored = user.notifyDmDefault();
        return stored == null ? NotificationLevel.ALL : stored;
    }

    @Transactional
    public NotificationLevel setAccountDefault(User user, NotificationLevel level) {
        requireConcrete(level);
        userRepository.findById(user.id())
                .orElseThrow(() -> new IllegalStateException("User missing: " + user.id()));
        userRepository.updateNotifyDefault(user.id(), level);
        return level;
    }

    @Transactional
    public NotificationLevel setAccountDmDefault(User user, NotificationLevel level) {
        requireConcrete(level);
        userRepository.findById(user.id())
                .orElseThrow(() -> new IllegalStateException("User missing: " + user.id()));
        userRepository.updateNotifyDmDefault(user.id(), level);
        return level;
    }

    @ReadOnly
    public NotificationLevel levelFor(Channel channel, User user) {
        return requireMembership(channel, user).notifyLevel();
    }

    @ReadOnly
    public NotificationLevel effectiveLevelFor(Channel channel, User user) {
        return requireMembership(channel, user).effectiveNotifyLevel(accountDefault(user));
    }

    @Transactional
    public NotificationLevel setLevelFor(Channel channel, User user, NotificationLevel level) {
        if (level == null) throw new IllegalArgumentException("Notification level is required");
        var membership = requireMembership(channel, user);
        memberRepository.updateNotifyLevel(membership.id(), level);
        return level;
    }

    public EmailNotifyDto accountEmailDefault(User user) {
        int effDelay = user.emailNotifyDelayMinutes() != null
                ? user.emailNotifyDelayMinutes() : defaultUnreadDelayMinutes;
        int effRepeat = user.emailNotifyRepeatMinutes() != null
                ? user.emailNotifyRepeatMinutes() : defaultRepeatDelayMinutes;
        return new EmailNotifyDto(
                user.emailNotifyEnabled(),
                user.emailNotifyDelayMinutes(),
                user.emailNotifyRepeatMinutes(),
                user.emailNotifyEnabled(),
                effDelay,
                effRepeat,
                defaultUnreadDelayMinutes,
                defaultRepeatDelayMinutes,
                mailEnabled);
    }

    @Transactional
    public EmailNotifyDto setAccountEmailDefault(User user, boolean enabled,
                                                 @Nullable Integer delayMinutes,
                                                 @Nullable Integer repeatMinutes) {
        validateDelay("delayMinutes", delayMinutes);
        validateDelay("repeatMinutes", repeatMinutes);
        var current = userRepository.findById(user.id())
                .orElseThrow(() -> new IllegalStateException("User missing: " + user.id()));
        boolean wasDisabled = !current.emailNotifyEnabled();
        userRepository.updateEmailNotifyDefault(current.id(), enabled, delayMinutes, repeatMinutes);
        if (wasDisabled && enabled) {
            Instant now = Instant.now();
            memberRepository.seedEmailWatermarkForUser(current.id(), now);
            conversationMemberRepository.seedEmailWatermarkForUser(current.id(), now);
        }
        var updated = userRepository.findById(current.id()).orElseThrow();
        return accountEmailDefault(updated);
    }

    @ReadOnly
    public EmailNotifyDto emailFor(Channel channel, User user) {
        var membership = requireMembership(channel, user);
        return toChannelEmailDto(membership, user);
    }

    public EmailNotifyDto emailFor(ChannelMember membership, User user) {
        return toChannelEmailDto(membership, user);
    }

    @Transactional
    public EmailNotifyDto setEmailFor(Channel channel, User user, @Nullable Boolean enabled,
                                      @Nullable Integer delayMinutes, @Nullable Integer repeatMinutes) {
        validateDelay("delayMinutes", delayMinutes);
        validateDelay("repeatMinutes", repeatMinutes);
        var current = userRepository.findById(user.id())
                .orElseThrow(() -> new IllegalStateException("User missing: " + user.id()));
        var membership = requireMembership(channel, current);
        boolean wasEffectivelyDisabled = !membership.effectiveEmailNotifyEnabled(current.emailNotifyEnabled());
        memberRepository.updateEmailNotify(membership.id(), enabled, delayMinutes, repeatMinutes);
        var updatedMembership = requireMembership(channel, current);
        if (wasEffectivelyDisabled && updatedMembership.effectiveEmailNotifyEnabled(current.emailNotifyEnabled())) {
            memberRepository.advanceEmailMessageWatermark(updatedMembership.id(), Instant.now());
        }
        return toChannelEmailDto(updatedMembership, current);
    }

    @ReadOnly
    public NotificationLevel levelFor(Conversation conversation, User user) {
        return requireMembership(conversation, user).notifyLevel();
    }

    @ReadOnly
    public NotificationLevel effectiveLevelFor(Conversation conversation, User user) {
        return requireMembership(conversation, user).effectiveNotifyLevel(accountDmDefault(user));
    }

    public Map<Long, NotificationLevel> effectiveLevelsFor(List<ConversationMember> rows, Map<Long, User> usersById) {
        var out = new HashMap<Long, NotificationLevel>(rows.size());
        for (var m : rows) {
            User u = usersById.get(m.userId());
            var dmDefault = u != null ? accountDmDefault(u) : NotificationLevel.ALL;
            out.put(m.userId(), m.effectiveNotifyLevel(dmDefault));
        }
        return out;
    }

    @Transactional
    public NotificationLevel setLevelFor(Conversation conversation, User user, NotificationLevel level) {
        if (level == null) throw new IllegalArgumentException("Notification level is required");
        var membership = requireMembership(conversation, user);
        conversationMemberRepository.updateNotifyLevel(membership.id(), level);
        return level;
    }

    private EmailNotifyDto toChannelEmailDto(ChannelMember membership, User user) {
        return new EmailNotifyDto(
                membership.emailNotifyEnabled(),
                membership.emailNotifyDelayMinutes(),
                membership.emailNotifyRepeatMinutes(),
                membership.effectiveEmailNotifyEnabled(user.emailNotifyEnabled()),
                membership.effectiveEmailNotifyDelayMinutes(user.emailNotifyDelayMinutes(), defaultUnreadDelayMinutes),
                membership.effectiveEmailNotifyRepeatMinutes(user.emailNotifyRepeatMinutes(), defaultRepeatDelayMinutes),
                defaultUnreadDelayMinutes,
                defaultRepeatDelayMinutes,
                mailEnabled);
    }

    private ChannelMember requireMembership(Channel channel, User user) {
        if (!Objects.equals(channel.tenantId(), user.tenantId())) {
            throw new ResourceNotFoundException("Channel not found: " + channel.id());
        }
        return memberRepository.findByChannelIdAndUserId(channel.id(), user.id())
                .orElseThrow(() -> new AccessDeniedException(
                        "Join the channel to see or change its notification setting."));
    }

    private ConversationMember requireMembership(Conversation conversation, User user) {
        if (!Objects.equals(conversation.tenantId(), user.tenantId())) {
            throw new ResourceNotFoundException("Conversation not found: " + conversation.id());
        }
        return conversationMemberRepository.findByConversationIdAndUserId(conversation.id(), user.id())
                .orElseThrow(() -> new AccessDeniedException(
                        "Not a participant in this conversation."));
    }

    private static void requireConcrete(@Nullable NotificationLevel level) {
        if (level == null || !level.isConcrete()) {
            throw new IllegalArgumentException("Account notification default must be ALL, MENTIONS, or NONE");
        }
    }

    private static void validateDelay(String field, @Nullable Integer minutes) {
        if (minutes != null && (minutes < 1 || minutes > 1440)) {
            throw new IllegalArgumentException(field + " must be between 1 and 1440 minutes");
        }
    }
}
