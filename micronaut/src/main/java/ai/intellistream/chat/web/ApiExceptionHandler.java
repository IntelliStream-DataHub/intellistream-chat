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
import ai.intellistream.chat.security.UnauthenticatedException;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Error;
import io.micronaut.serde.annotation.Serdeable;

@Controller
public class ApiExceptionHandler {

    @Error(global = true, exception = PublicBadRequestException.class)
    public HttpResponse<ErrorBody> badRequest(HttpRequest<?> req, PublicBadRequestException ex) {
        return HttpResponse.status(HttpStatus.BAD_REQUEST).body(new ErrorBody(ex.getMessage()));
    }

    @Error(global = true, exception = ResourceNotFoundException.class)
    public HttpResponse<ErrorBody> notFound(HttpRequest<?> req, ResourceNotFoundException ex) {
        return HttpResponse.status(HttpStatus.NOT_FOUND).body(new ErrorBody(ex.getMessage()));
    }

    @Error(global = true, exception = UnauthenticatedException.class)
    public HttpResponse<ErrorBody> unauthorized(HttpRequest<?> req, UnauthenticatedException ex) {
        return HttpResponse.status(HttpStatus.UNAUTHORIZED).body(new ErrorBody(ex.getMessage()));
    }

    @Error(global = true, exception = AccessDeniedException.class)
    public HttpResponse<ErrorBody> forbidden(HttpRequest<?> req, AccessDeniedException ex) {
        return HttpResponse.status(HttpStatus.FORBIDDEN).body(new ErrorBody(ex.getMessage()));
    }

    @Error(global = true, exception = AccountSuspendedException.class)
    public HttpResponse<String> suspended(HttpRequest<?> req, AccountSuspendedException ex) {
        return SuspensionEnforcementFilter.denyResponse(req.getPath());
    }

    @Error(global = true, exception = RateLimitExceededException.class)
    public HttpResponse<ErrorBody> rateLimited(HttpRequest<?> req, RateLimitExceededException ex) {
        return HttpResponse.status(HttpStatus.TOO_MANY_REQUESTS).body(new ErrorBody(ex.getMessage()));
    }

    @Serdeable
    public record ErrorBody(String error) {}
}
