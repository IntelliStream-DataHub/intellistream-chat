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

package ai.intellistream.chat.mcp;

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.AccessDeniedException;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.security.TenantContext;
import io.micronaut.context.annotation.Value;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Produces;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.rules.SecurityRule;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stateless Streamable HTTP Model Context Protocol (MCP) server endpoint at {@code /mcp}.
 *
 * <p><strong>Tenant pinning:</strong> Personal API keys are bound to a single
 * {@code (tenant_id, user_id)} at authentication time, and multi-org Bearer JWTs resolve one
 * {@link TenantContext} via {@code X-Tenant} or custom-domain {@code Host} in
 * {@code TenantResolutionFilter} before reaching this controller. Every JSON-RPC dispatch runs
 * strictly inside that resolved {@link TenantContext}.
 *
 * <p><strong>Layered rate limits:</strong> Enforces an outer HTTP envelope cap
 * ({@code mcp-http-request}: 300/min, HTTP {@code 429}) and a per-user {@code tools/call} cap
 * ({@code mcp-tool-call}: 120/min, JSON-RPC {@code isError: true}) on top of the per-action
 * budgets shared with REST controllers inside {@link McpToolDispatcher}.
 */
@Controller("/mcp")
@Secured(SecurityRule.IS_AUTHENTICATED)
@ExecuteOn(TaskExecutors.BLOCKING)
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    public static final int MAX_BODY_BYTES = 64 * 1024;
    private static final String SERVER_INSTRUCTIONS =
            "IntelliStream Chat MCP server. Use list_channels / list_conversations / list_users to "
                    + "discover destinations, and send_channel_message or send_direct_message to notify "
                    + "users (pass your own username from whoami to notify the API-key owner directly).";

    private final McpToolDispatcher dispatcher;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final JsonMapper wireMapper = McpProtocol.WIRE_MAPPER;
    private final String appVersion;
    private final boolean enabled;

    public McpController(McpToolDispatcher dispatcher,
                         CurrentUser currentUser,
                         RateLimiter rateLimiter,
                         @Value("${ichat.mcp.enabled:true}") boolean enabled) {
        this.dispatcher = dispatcher;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        var v = McpController.class.getPackage().getImplementationVersion();
        this.appVersion = v != null ? v : "2.0.0";
        this.enabled = enabled;
    }

    @Get
    public HttpResponse<Void> getNotSupported() {
        if (!enabled) {
            return HttpResponse.<Void>status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        return HttpResponse.<Void>status(HttpStatus.METHOD_NOT_ALLOWED)
                .header(HttpHeaders.ALLOW, "POST, DELETE")
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Delete
    public HttpResponse<Void> closeSession() {
        if (!enabled) {
            return HttpResponse.<Void>status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        return HttpResponse.<Void>noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @Post
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public HttpResponse<String> handle(ServerHttpRequest<?> request,
                                       Authentication auth,
                                       TenantContext tenant) throws IOException {
        if (!enabled) {
            // Release StreamingNettyByteBody on every early exit before toInputStream().
            request.byteBody().allowDiscard();
            return json(HttpStatus.NOT_FOUND,
                    McpProtocol.errorResponse(null, McpProtocol.METHOD_NOT_FOUND, "MCP server is disabled."));
        }
        User me;
        try {
            me = currentUser.resolve(auth, tenant);
        } catch (RuntimeException ex) {
            request.byteBody().allowDiscard();
            throw ex;
        }
        if (!rateLimiter.tryAcquire(me, "mcp-http-request", 300, Duration.ofMinutes(1))) {
            request.byteBody().allowDiscard();
            return HttpResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "60")
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(McpProtocol.writeJson(wireMapper, McpProtocol.errorResponse(
                            null, McpProtocol.INVALID_REQUEST, "MCP request rate limit exceeded (300/min).")));
        }

        var byteBody = request.byteBody();
        long declared = byteBody.expectedLength().orElse(request.getContentLength());
        if (declared > MAX_BODY_BYTES) {
            byteBody.allowDiscard();
            return json(HttpStatus.REQUEST_ENTITY_TOO_LARGE,
                    McpProtocol.errorResponse(null, McpProtocol.INVALID_REQUEST,
                            "JSON-RPC request body exceeds 64 KiB limit."));
        }
        byte[] rawBytes;
        try (var in = byteBody.toInputStream()) {
            rawBytes = in.readNBytes(MAX_BODY_BYTES + 1);
        }
        if (rawBytes.length > MAX_BODY_BYTES) {
            return json(HttpStatus.REQUEST_ENTITY_TOO_LARGE,
                    McpProtocol.errorResponse(null, McpProtocol.INVALID_REQUEST,
                            "JSON-RPC request body exceeds 64 KiB limit."));
        }
        if (isBlankAscii(rawBytes)) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(null, McpProtocol.PARSE_ERROR, "Empty JSON-RPC request body."));
        }

        JsonNode root;
        try {
            root = wireMapper.readValue(rawBytes, JsonNode.class);
        } catch (IOException | RuntimeException ex) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(null, McpProtocol.PARSE_ERROR, "Malformed JSON payload."));
        }
        if (root == null || !root.isObject()) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(null, McpProtocol.INVALID_REQUEST, "JSON-RPC request must be an object."));
        }
        if (!McpProtocol.hasValidId(root)) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(null, McpProtocol.INVALID_REQUEST,
                            "JSON-RPC \"id\" must be a string, number, or null."));
        }

        var id = McpProtocol.extractId(root);
        var isNotification = root.get("id") == null;
        var jsonrpcNode = root.get("jsonrpc");
        var methodNode = root.get("method");
        var jsonrpc = jsonrpcNode != null && jsonrpcNode.isString() ? jsonrpcNode.getStringValue() : null;
        var method = methodNode != null && methodNode.isString() ? methodNode.getStringValue() : null;
        if (!"2.0".equals(jsonrpc) || method == null || method.isBlank()) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_REQUEST,
                            "Request must include \"jsonrpc\": \"2.0\" and a string \"method\"."));
        }

        if (isNotification) {
            return HttpResponse.<String>status(HttpStatus.ACCEPTED)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
        }

        var params = root.get("params");
        return switch (method) {
            case "initialize" -> json(HttpStatus.OK, McpProtocol.resultResponse(id, initializeResult(params)));
            case "ping" -> json(HttpStatus.OK, McpProtocol.resultResponse(id, Map.of()));
            case "tools/list" -> json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    Map.of("tools", dispatcher.definitions())));
            case "tools/call" -> handleToolCall(id, me, tenant, params);
            default -> json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.METHOD_NOT_FOUND, "Unsupported method: " + method));
        };
    }

    private Map<String, Object> initializeResult(@Nullable JsonNode params) {
        String requested = params != null && params.isObject()
                && params.get("protocolVersion") != null && params.get("protocolVersion").isString()
                ? params.get("protocolVersion").getStringValue()
                : null;
        var result = new LinkedHashMap<String, Object>();
        result.put("protocolVersion", McpProtocol.negotiateVersion(requested));
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of("name", "intellistream-chat", "version", appVersion));
        result.put("instructions", SERVER_INSTRUCTIONS);
        return result;
    }

    private HttpResponse<String> handleToolCall(@Nullable Object id,
                                                User me,
                                                TenantContext tenant,
                                                @Nullable JsonNode params) {
        if (!rateLimiter.tryAcquire(me, "mcp-tool-call", 120, Duration.ofMinutes(1))) {
            return json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    McpProtocol.toolTextResult("Rate limit exceeded (120 MCP tool calls/min).", true)));
        }
        if (params == null || !params.isObject()
                || params.get("name") == null || !params.get("name").isString()) {
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_PARAMS, "tools/call requires a string \"name\"."));
        }
        var toolName = params.get("name").getStringValue();
        var arguments = params.get("arguments");
        if (arguments != null && !arguments.isNull() && !arguments.isObject()) {
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_PARAMS, "\"arguments\" must be a JSON object."));
        }
        try {
            var toolResult = dispatcher.call(me, tenant, toolName, arguments);
            return json(HttpStatus.OK, McpProtocol.resultResponse(id, toolResult));
        } catch (McpToolDispatcher.UnknownToolException unknown) {
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_PARAMS, unknown.getMessage()));
        } catch (PublicBadRequestException | IllegalArgumentException | ResourceNotFoundException
                 | AccessDeniedException | RateLimitExceededException userErr) {
            return json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    McpProtocol.toolTextResult(userErr.getMessage(), true)));
        } catch (Exception ex) {
            log.warn("MCP tool '{}' failed for user {}", toolName, me.username(), ex);
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INTERNAL_ERROR, "Tool execution failed."));
        }
    }

    private HttpResponse<String> json(HttpStatus status, Object body) {
        return HttpResponse.status(status)
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(McpProtocol.writeJson(wireMapper, body));
    }

    private static boolean isBlankAscii(byte[] bytes) {
        for (byte b : bytes) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return false;
            }
        }
        return true;
    }
}
