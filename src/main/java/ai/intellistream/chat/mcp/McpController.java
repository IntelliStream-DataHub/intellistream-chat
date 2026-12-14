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

import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.security.Principal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stateless Streamable HTTP Model Context Protocol (MCP) server endpoint at {@code /mcp}.
 *
 * <p>Accepts JSON-RPC 2.0 requests authenticated with a personal API key
 * ({@code Authorization: Bearer ichat_...}) or a Keycloak bearer JWT. Works directly with Claude
 * Code, Claude Desktop, Antigravity, Cursor, Codex, and any standard MCP Streamable HTTP client.
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    /** Hard cap on a single JSON-RPC request body (64 KiB — well above the 8,000-char message limit). */
    public static final int MAX_BODY_BYTES = 64 * 1024;
    private static final String SERVER_INSTRUCTIONS =
            "IntelliStream Chat MCP server. Use list_channels / list_conversations / list_users to "
                    + "discover destinations, and send_channel_message or send_direct_message to notify "
                    + "users (pass your own username from whoami to notify the API-key owner directly).";

    private final McpToolDispatcher dispatcher;
    private final CurrentUser currentUser;
    private final RateLimiter rateLimiter;
    private final ObjectMapper wireMapper;
    private final String appVersion;
    private final boolean enabled;

    public McpController(McpToolDispatcher dispatcher,
                         CurrentUser currentUser,
                         RateLimiter rateLimiter,
                         ObjectProvider<BuildProperties> buildProperties,
                         @Value("${ichat.mcp.enabled:true}") boolean enabled) {
        this.dispatcher = dispatcher;
        this.currentUser = currentUser;
        this.rateLimiter = rateLimiter;
        this.wireMapper = McpProtocol.WIRE_MAPPER;
        var bp = buildProperties == null ? null : buildProperties.getIfAvailable();
        this.appVersion = bp != null && bp.getVersion() != null ? bp.getVersion() : "1.0.0";
        this.enabled = enabled;
    }

    /** Stateless Streamable HTTP MCP servers without server-initiated SSE streams answer 405 on GET. */
    @GetMapping
    public ResponseEntity<Void> getNotSupported() {
        if (!enabled) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .cacheControl(CacheControl.noStore())
                    .build();
        }
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .header(HttpHeaders.ALLOW, "POST, DELETE")
                .cacheControl(CacheControl.noStore())
                .build();
    }

    /** Acknowledge client session close cleanly (stateless server). */
    @DeleteMapping
    public ResponseEntity<Void> closeSession() {
        if (!enabled) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .cacheControl(CacheControl.noStore())
                    .build();
        }
        return ResponseEntity.noContent()
                .cacheControl(CacheControl.noStore())
                .build();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> handle(HttpServletRequest request,
                                         Principal principal) throws IOException {
        if (!enabled) {
            return json(HttpStatus.NOT_FOUND,
                    McpProtocol.errorResponse(null, McpProtocol.METHOD_NOT_FOUND, "MCP server is disabled."));
        }
        var me = currentUser.resolve(principal);
        if (!rateLimiter.tryAcquire(me.getUsername(), "mcp-http-request", 300, Duration.ofMinutes(1))) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "60")
                    .contentType(MediaType.APPLICATION_JSON)
                    .cacheControl(CacheControl.noStore())
                    .body(wireMapper.writeValueAsString(McpProtocol.errorResponse(
                            null, McpProtocol.INVALID_REQUEST, "MCP request rate limit exceeded (300/min).")));
        }
        // Reject declared oversized bodies before reading a single byte (nginx/HAProxy disable
        // body limits for streaming file uploads, so the controller must enforce its own cap).
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return json(HttpStatus.CONTENT_TOO_LARGE,
                    McpProtocol.errorResponse(null, McpProtocol.INVALID_REQUEST,
                            "JSON-RPC request body exceeds 64 KiB limit."));
        }
        byte[] rawBytes;
        try (var in = request.getInputStream()) {
            rawBytes = in.readNBytes(MAX_BODY_BYTES + 1);
        }
        if (rawBytes.length > MAX_BODY_BYTES) {
            return json(HttpStatus.CONTENT_TOO_LARGE,
                    McpProtocol.errorResponse(null, McpProtocol.INVALID_REQUEST,
                            "JSON-RPC request body exceeds 64 KiB limit."));
        }
        if (isBlankAscii(rawBytes)) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(null, McpProtocol.PARSE_ERROR, "Empty JSON-RPC request body."));
        }

        JsonNode root;
        try {
            root = wireMapper.readTree(rawBytes);
        } catch (JacksonException ex) {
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
        var isNotification = !root.has("id");
        var jsonrpc = root.has("jsonrpc") && root.get("jsonrpc").isString() ? root.get("jsonrpc").asString() : null;
        var method = root.has("method") && root.get("method").isString() ? root.get("method").asString() : null;
        if (!"2.0".equals(jsonrpc) || method == null || method.isBlank()) {
            return json(HttpStatus.BAD_REQUEST,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_REQUEST,
                            "Request must include \"jsonrpc\": \"2.0\" and a string \"method\"."));
        }

        // JSON-RPC notifications (no id, e.g. notifications/initialized, notifications/cancelled)
        // receive 202 Accepted with no body per the MCP Streamable HTTP specification.
        if (isNotification) {
            return ResponseEntity.accepted()
                    .cacheControl(CacheControl.noStore())
                    .build();
        }

        var params = root.get("params");
        return switch (method) {
            case "initialize" -> json(HttpStatus.OK, McpProtocol.resultResponse(id, initializeResult(params)));
            case "ping" -> json(HttpStatus.OK, McpProtocol.resultResponse(id, Map.of()));
            case "tools/list" -> json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    Map.of("tools", dispatcher.definitions())));
            case "tools/call" -> handleToolCall(id, me, params);
            default -> json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.METHOD_NOT_FOUND, "Unsupported method: " + method));
        };
    }

    private Map<String, Object> initializeResult(JsonNode params) {
        String requested = params != null && params.has("protocolVersion") && params.get("protocolVersion").isString()
                ? params.get("protocolVersion").asString()
                : null;
        var result = new LinkedHashMap<String, Object>();
        result.put("protocolVersion", McpProtocol.negotiateVersion(requested));
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of("name", "intellistream-chat", "version", appVersion));
        result.put("instructions", SERVER_INSTRUCTIONS);
        return result;
    }

    private ResponseEntity<String> handleToolCall(Object id,
                                                  ai.intellistream.chat.domain.User me,
                                                  JsonNode params) {
        if (!rateLimiter.tryAcquire(me.getUsername(), "mcp-tool-call", 120, Duration.ofMinutes(1))) {
            return json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    McpProtocol.toolTextResult("Rate limit exceeded (120 MCP tool calls/min).", true)));
        }
        if (params == null || !params.isObject() || !params.has("name") || !params.get("name").isString()) {
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_PARAMS, "tools/call requires a string \"name\"."));
        }
        var toolName = params.get("name").asString();
        var arguments = params.get("arguments");
        if (arguments != null && !arguments.isNull() && !arguments.isObject()) {
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_PARAMS, "\"arguments\" must be a JSON object."));
        }
        try {
            var toolResult = dispatcher.call(me, toolName, arguments);
            return json(HttpStatus.OK, McpProtocol.resultResponse(id, toolResult));
        } catch (McpToolDispatcher.UnknownToolException unknown) {
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INVALID_PARAMS, unknown.getMessage()));
        } catch (ResourceNotFoundException | AccessDeniedException denied) {
            // Answer identically whether the room/message does not exist or the caller may not see
            // it, so MCP tool errors cannot distinguish private rooms from absent IDs.
            return json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    McpProtocol.toolTextResult("Not found or not accessible.", true)));
        } catch (PublicBadRequestException | IllegalArgumentException | RateLimitExceededException userErr) {
            return json(HttpStatus.OK, McpProtocol.resultResponse(id,
                    McpProtocol.toolTextResult(userErr.getMessage(), true)));
        } catch (Exception ex) {
            log.warn("MCP tool '{}' failed for user {}", toolName, me.getUsername(), ex);
            return json(HttpStatus.OK,
                    McpProtocol.errorResponse(id, McpProtocol.INTERNAL_ERROR, "Tool execution failed."));
        }
    }

    private ResponseEntity<String> json(HttpStatus status, Object body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(wireMapper.writeValueAsString(body));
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
