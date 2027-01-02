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

import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.NotificationPreferenceService;
import ai.intellistream.chat.web.dto.EmailNotifyDto;
import ai.intellistream.chat.web.dto.NotifyLevelDto;
import ai.intellistream.chat.web.dto.SetAccountEmailNotifyRequest;
import ai.intellistream.chat.web.dto.SetChannelEmailNotifyRequest;
import ai.intellistream.chat.web.dto.SetNotifyLevelRequest;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Put;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import jakarta.validation.Valid;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class NotificationPreferenceRestController {

    private final NotificationPreferenceService preferences;
    private final ChannelService channelService;
    private final ConversationService conversationService;
    private final CurrentUser currentUser;

    public NotificationPreferenceRestController(NotificationPreferenceService preferences,
                                                ChannelService channelService,
                                                ConversationService conversationService,
                                                CurrentUser currentUser) {
        this.preferences = preferences;
        this.channelService = channelService;
        this.conversationService = conversationService;
        this.currentUser = currentUser;
    }

    @Get("/api/channels/{id}/notify")
    public NotifyLevelDto channelLevel(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        return NotifyLevelDto.of(preferences.levelFor(channel, me));
    }

    @Put("/api/channels/{id}/notify")
    public NotifyLevelDto setChannelLevel(@PathVariable Long id,
                                          @Body @Valid SetNotifyLevelRequest body,
                                          Authentication auth,
                                          TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        return NotifyLevelDto.of(preferences.setLevelFor(channel, me, body.level()));
    }

    @Get("/api/conversations/{id}/notify")
    public NotifyLevelDto conversationLevel(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var conversation = conversationService.requireById(me.tenantId(), id);
        return NotifyLevelDto.of(preferences.levelFor(conversation, me));
    }

    @Put("/api/conversations/{id}/notify")
    public NotifyLevelDto setConversationLevel(@PathVariable Long id,
                                               @Body @Valid SetNotifyLevelRequest body,
                                               Authentication auth,
                                               TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var conversation = conversationService.requireById(me.tenantId(), id);
        return NotifyLevelDto.of(preferences.setLevelFor(conversation, me, body.level()));
    }

    @Get("/api/profile/notify-default")
    public NotifyLevelDto accountDefault(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return NotifyLevelDto.of(preferences.accountDefault(me));
    }

    @Put("/api/profile/notify-default")
    public NotifyLevelDto setAccountDefault(@Body @Valid SetNotifyLevelRequest body,
                                            Authentication auth,
                                            TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return NotifyLevelDto.of(preferences.setAccountDefault(me, body.level()));
    }

    @Get("/api/profile/notify-dm-default")
    public NotifyLevelDto accountDmDefault(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return NotifyLevelDto.of(preferences.accountDmDefault(me));
    }

    @Put("/api/profile/notify-dm-default")
    public NotifyLevelDto setAccountDmDefault(@Body @Valid SetNotifyLevelRequest body,
                                              Authentication auth,
                                              TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return NotifyLevelDto.of(preferences.setAccountDmDefault(me, body.level()));
    }

    @Get("/api/channels/{id}/email-notify")
    public EmailNotifyDto channelEmailNotify(@PathVariable Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        return preferences.emailFor(channel, me);
    }

    @Put("/api/channels/{id}/email-notify")
    public EmailNotifyDto setChannelEmailNotify(@PathVariable Long id,
                                                @Body @Valid SetChannelEmailNotifyRequest body,
                                                Authentication auth,
                                                TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        var channel = channelService.requireById(me.tenantId(), id);
        return preferences.setEmailFor(channel, me, body.enabled(), body.delayMinutes(), body.repeatMinutes());
    }

    @Get("/api/profile/email-notify-default")
    public EmailNotifyDto accountEmailDefault(Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return preferences.accountEmailDefault(me);
    }

    @Put("/api/profile/email-notify-default")
    public EmailNotifyDto setAccountEmailDefault(@Body @Valid SetAccountEmailNotifyRequest body,
                                                 Authentication auth,
                                                 TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        return preferences.setAccountEmailDefault(me, body.enabled(), body.delayMinutes(), body.repeatMinutes());
    }
}
