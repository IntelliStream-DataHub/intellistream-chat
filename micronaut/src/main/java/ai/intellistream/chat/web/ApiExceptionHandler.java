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

import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.moderation.SuspensionEnforcementFilter;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.StorageQuotaExceededException;
import ai.intellistream.chat.security.StorageUnavailableException;
import ai.intellistream.chat.security.UnauthenticatedException;
import ai.intellistream.chat.security.UploadTooLargeException;
import ai.intellistream.chat.service.UserFileService;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Error;
import io.micronaut.serde.annotation.Serdeable;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

/**
 * Global exception handler returning redacted error envelopes matching Spring's
 * {@code ApiExceptionHandler} contract ({@code code}, {@code message}, {@code traceId},
 * {@code error}) while logging full exception details server-side.
 */
@Controller
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @Error(global = true, exception = IllegalArgumentException.class)
    public HttpResponse<ErrorBody> badRequest(HttpRequest<?> req, IllegalArgumentException ex) {
        return envelope(HttpStatus.BAD_REQUEST, "bad_request", ex);
    }

    @Error(global = true, exception = PublicBadRequestException.class)
    public HttpResponse<ErrorBody> publicBadRequest(HttpRequest<?> req, PublicBadRequestException ex) {
        var traceId = newTraceId();
        log.warn("[trace={}] bad_request: {}", traceId, ex.getMessage());
        var msg = ex.getMessage() == null ? "Bad request." : ex.getMessage();
        return HttpResponse.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorBody("bad_request", msg, traceId, msg));
    }

    @Error(global = true, exception = IllegalStateException.class)
    public HttpResponse<ErrorBody> conflict(HttpRequest<?> req, IllegalStateException ex) {
        return envelope(HttpStatus.CONFLICT, "conflict", ex);
    }

    @Error(global = true, exception = ResourceNotFoundException.class)
    public HttpResponse<ErrorBody> notFound(HttpRequest<?> req, ResourceNotFoundException ex) {
        return envelope(HttpStatus.NOT_FOUND, "not_found", ex);
    }

    @Error(global = true, exception = UnauthenticatedException.class)
    public HttpResponse<ErrorBody> unauthorized(HttpRequest<?> req, UnauthenticatedException ex) {
        return envelope(HttpStatus.UNAUTHORIZED, "unauthorized", ex);
    }

    @Error(global = true, exception = AccessDeniedException.class)
    public HttpResponse<ErrorBody> forbidden(HttpRequest<?> req, AccessDeniedException ex) {
        return envelope(HttpStatus.FORBIDDEN, "forbidden", ex);
    }

    @Error(global = true, exception = AccountSuspendedException.class)
    public HttpResponse<String> suspended(HttpRequest<?> req, AccountSuspendedException ex) {
        return SuspensionEnforcementFilter.denyResponse(req.getPath());
    }

    @Error(global = true, exception = UploadTooLargeException.class)
    public HttpResponse<UploadTooLargeBody> uploadTooLarge(HttpRequest<?> req, UploadTooLargeException ex) {
        var traceId = newTraceId();
        log.warn("[trace={}] upload_too_large: maxBytes={}", traceId, ex.getMaxBytes());
        return HttpResponse.status(HttpStatus.REQUEST_ENTITY_TOO_LARGE)
                .body(new UploadTooLargeBody("upload_too_large", ex.getMessage(),
                        ex.getMaxBytes(), traceId, ex.getMessage()));
    }

    @Error(global = true, exception = StorageQuotaExceededException.class)
    public HttpResponse<StorageQuotaBody> storageQuota(HttpRequest<?> req, StorageQuotaExceededException ex) {
        var traceId = newTraceId();
        log.warn("[trace={}] storage_quota_exceeded: used={} quota={}",
                traceId, ex.getUsedBytes(), ex.getQuotaBytes());
        return HttpResponse.status(HttpStatus.REQUEST_ENTITY_TOO_LARGE)
                .body(new StorageQuotaBody("storage_quota_exceeded", ex.getMessage(),
                        ex.getQuotaBytes(), ex.getUsedBytes(), ex.getRemainingBytes(),
                        traceId, ex.getMessage()));
    }

    @Error(global = true, exception = StorageUnavailableException.class)
    public HttpResponse<ErrorBody> storageUnavailable(HttpRequest<?> req, StorageUnavailableException ex) {
        var traceId = newTraceId();
        log.error("[trace={}] storage_unavailable: {}", traceId, ex.getMessage(), ex);
        var msg = "The server is out of storage space — an administrator has been notified.";
        return HttpResponse.status(HttpStatus.INSUFFICIENT_STORAGE)
                .header("Retry-After", "300")
                .body(new ErrorBody("storage_unavailable", msg, traceId, msg));
    }

    @Error(global = true, exception = UserFileService.FileDeleteRefusedException.class)
    public HttpResponse<ErrorBody> fileDeleteRefused(HttpRequest<?> req,
                                                     UserFileService.FileDeleteRefusedException ex) {
        var traceId = newTraceId();
        log.info("[trace={}] file_delete_refused: {}", traceId, ex.getMessage());
        var msg = ex.getMessage() == null ? "That file cannot be deleted here." : ex.getMessage();
        return HttpResponse.status(HttpStatus.CONFLICT)
                .body(new ErrorBody("file_delete_refused", msg, traceId, msg));
    }

    @Error(global = true, exception = RateLimitExceededException.class)
    public HttpResponse<ErrorBody> rateLimited(HttpRequest<?> req, RateLimitExceededException ex) {
        var traceId = newTraceId();
        log.warn("[trace={}] rate_limited: {}", traceId, ex.getMessage());
        var msg = "Too many requests — slow down.";
        return HttpResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "30")
                .body(new ErrorBody("rate_limited", msg, traceId, msg));
    }

    @Error(global = true, exception = ConstraintViolationException.class)
    public HttpResponse<ErrorBody> validation(HttpRequest<?> req, ConstraintViolationException ex) {
        var msg = ex.getConstraintViolations().stream()
                .findFirst()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .orElse("validation failed");
        var traceId = newTraceId();
        log.warn("[trace={}] validation: {}", traceId, msg);
        return HttpResponse.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorBody("validation", msg, traceId, msg));
    }

    private static HttpResponse<ErrorBody> envelope(HttpStatus status, String code, Throwable ex) {
        var traceId = newTraceId();
        log.warn("[trace={}] {}: {}", traceId, code, ex.toString());
        var publicMessage = switch (code) {
            case "unauthorized" -> "Authentication required.";
            case "forbidden"    -> "Not allowed.";
            case "conflict"     -> "Conflicting state — refresh and retry.";
            case "not_found"    -> "Not found.";
            default             -> "Request rejected.";
        };
        return HttpResponse.status(status)
                .body(new ErrorBody(code, publicMessage, traceId, publicMessage));
    }

    private static String newTraceId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @Serdeable
    public record ErrorBody(String code, String message, String traceId, String error) {}

    @Serdeable
    public record UploadTooLargeBody(String code, String message, long maxBytes,
                                     String traceId, String error) {}

    @Serdeable
    public record StorageQuotaBody(String code, String message, long quotaBytes, long usedBytes,
                                   long remainingBytes, String traceId, String error) {}
}
