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

import ai.intellistream.chat.domain.Attachment;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.TenantContext;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelExtrasHook;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.web.dto.AttachmentDto;
import ai.intellistream.chat.web.dto.HtmlPreviewDto;
import ai.intellistream.chat.web.dto.MarkdownPreviewDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.ws.ChannelAlertPublisher;
import ai.intellistream.chat.ws.WsHub;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

@Controller
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class AttachmentRestController {

    private final AttachmentService attachmentService;
    private final ChannelService channelService;
    private final MarkdownRenderer markdown;
    private final CurrentUser currentUser;
    private final WsHub wsHub;
    private final RateLimiter rateLimiter;
    private final ChannelAlertPublisher channelAlerts;
    private final ChannelExtrasHook extras;

    public AttachmentRestController(AttachmentService attachmentService,
                                    ChannelService channelService,
                                    MarkdownRenderer markdown,
                                    CurrentUser currentUser,
                                    WsHub wsHub,
                                    RateLimiter rateLimiter,
                                    ChannelAlertPublisher channelAlerts,
                                    @Nullable ChannelExtrasHook extras) {
        this.attachmentService = attachmentService;
        this.channelService = channelService;
        this.markdown = markdown;
        this.currentUser = currentUser;
        this.wsHub = wsHub;
        this.rateLimiter = rateLimiter;
        this.channelAlerts = channelAlerts;
        this.extras = extras != null ? extras : ChannelExtrasHook.NOOP;
    }

    @Post("/api/channels/{channelId}/attachments")
    @Consumes(MediaType.ALL)
    public MessageDto upload(@PathVariable Long channelId,
                             ServerHttpRequest<?> request,
                             Authentication auth,
                             TenantContext tenant) throws IOException {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "attachment-upload", 10, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("upload rate exceeded");
        }
        var channel = channelService.requireById(me.tenantId(), channelId);
        var maxBytes = currentUser.uploadCapBytes(auth, tenant);
        AttachmentService.UploadResult result;
        try (var upload = RawUpload.from(request, true)) {
            result = attachmentService.upload(
                    channel, me, upload.filename(), upload.contentType(), upload.declaredLength(),
                    maxBytes, upload.caption(), upload.body());
        }

        var message = result.message();
        var dto = MessageDto.from(message, me,
                markdown.render(me.tenantId(), message.bodyMarkdown()),
                List.of(AttachmentDto.from(result.attachment())),
                List.of(), 0L, result.mentionedUsernames(), null, null);
        wsHub.broadcast("/topic/channels/" + channelId, MessageEvent.created(dto));
        channelAlerts.alertMessage(me.tenantId(), me.id(), dto);
        extras.unfurlChannelMessage(me.tenantId(), dto);
        return dto;
    }

    @Get("/api/attachments/{id}/markdown")
    public MarkdownPreviewDto markdownPreview(@PathVariable Long id,
                                              Authentication auth,
                                              TenantContext tenant) throws IOException {
        var attachment = requireForPreview(id, auth, tenant);
        return AttachmentPreviews.markdown(attachment.filename(), attachment.contentType(),
                attachmentService.resolve(attachment), markdown);
    }

    @Get("/api/attachments/{id}/html")
    public HtmlPreviewDto htmlPreview(@PathVariable Long id,
                                      Authentication auth,
                                      TenantContext tenant) throws IOException {
        var attachment = requireForPreview(id, auth, tenant);
        return AttachmentPreviews.html(attachment.filename(), attachment.contentType(),
                attachmentService.resolve(attachment));
    }

    private Attachment requireForPreview(Long id, Authentication auth, TenantContext tenant) {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "attachment-preview", 30, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("attachment preview rate exceeded");
        }
        return attachmentService.requireForDownload(id, me);
    }

    @Get("/api/attachments/{id}/download")
    public HttpResponse<?> download(@PathVariable Long id,
                                    @Nullable @QueryValue("disposition") String dispositionParam,
                                    HttpRequest<?> request,
                                    Authentication auth,
                                    TenantContext tenant) throws IOException {
        var me = currentUser.resolve(auth, tenant);
        if (!rateLimiter.tryAcquire(me, "attachment-download", 200, Duration.ofMinutes(1))) {
            throw new RateLimitExceededException("attachment download rate exceeded");
        }
        var attachment = attachmentService.requireForDownload(id, me);
        var path = attachmentService.resolve(attachment);
        var etag = "\"" + attachment.storageKey() + "\"";
        return UploadParts.fileResponse(request, path,
                attachment.filename(), attachment.contentType(), dispositionParam, etag);
    }
}
