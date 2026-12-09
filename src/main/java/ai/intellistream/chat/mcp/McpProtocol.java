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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wire-format constants and JSON-RPC 2.0 envelope builders for the Streamable HTTP
 * Model Context Protocol server ({@code POST /mcp}).
 */
public final class McpProtocol {

    /**
     * Dedicated plain Jackson mapper for MCP JSON-RPC 2.0 frames and tool JSON payloads.
     *
     * <p>The application's shared Spring {@link ObjectMapper} installs {@code JacksonConfig}'s
     * boxed-{@code Long} {@code ToStringSerializer} (for browser JS {@code MAX_SAFE_INTEGER}
     * safety). JSON-RPC 2.0 §5 requires echoing numeric request {@code id}s as JSON numbers, and
     * MCP tool fields like {@code replyCount} and {@code total} are JSON integers — using this
     * mapper keeps the MCP wire format strictly spec-compliant.
     */
    public static final ObjectMapper WIRE_MAPPER = JsonMapper.builder().build();

    public static final String LATEST_PROTOCOL_VERSION = "2025-06-18";
    public static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of(
            "2025-06-18",
            "2025-03-26",
            "2024-11-05"
    );

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    private McpProtocol() {}

    public static String negotiateVersion(String requested) {
        if (requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested)) {
            return requested;
        }
        return LATEST_PROTOCOL_VERSION;
    }

    public static Map<String, Object> resultResponse(Object id, Object result) {
        var out = new LinkedHashMap<String, Object>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    public static Map<String, Object> errorResponse(Object id, int code, String message) {
        var err = new LinkedHashMap<String, Object>();
        err.put("code", code);
        err.put("message", message);
        var out = new LinkedHashMap<String, Object>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", err);
        return out;
    }

    public static Map<String, Object> toolTextResult(String text, boolean isError) {
        var safeText = text == null ? "Request failed." : text;
        var out = new LinkedHashMap<String, Object>();
        out.put("content", List.of(Map.of("type", "text", "text", safeText)));
        out.put("isError", isError);
        return out;
    }

    public static Map<String, Object> toolJsonResult(ObjectMapper mapper, Object payload) {
        return toolTextResult(mapper.writeValueAsString(payload), false);
    }

    /**
     * JSON-RPC 2.0 §4 allows {@code id} to be absent (notification), null, a string, or a number.
     * Objects, arrays, and booleans are invalid.
     */
    public static boolean hasValidId(JsonNode root) {
        if (!root.has("id")) {
            return true;
        }
        var idNode = root.get("id");
        return idNode == null || idNode.isNull() || idNode.isString() || idNode.isNumber();
    }

    /**
     * Returns the raw {@link JsonNode} for {@code id} (or {@code null}) so numeric and string IDs
     * serialize back with their exact JSON token type even under custom {@code Long} serializers.
     */
    public static JsonNode extractId(JsonNode root) {
        var idNode = root.get("id");
        if (idNode == null || idNode.isNull()) {
            return null;
        }
        if (idNode.isString() || idNode.isNumber()) {
            return idNode;
        }
        return null;
    }

    public static Map<String, Object> toolDef(String name,
                                              String description,
                                              Map<String, Object> properties,
                                              List<String> required,
                                              boolean readOnly) {
        var schema = new LinkedHashMap<String, Object>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);

        var annotations = new LinkedHashMap<String, Object>();
        annotations.put("readOnlyHint", readOnly);
        annotations.put("destructiveHint", false);
        annotations.put("idempotentHint", readOnly);
        annotations.put("openWorldHint", false);

        var def = new LinkedHashMap<String, Object>();
        def.put("name", name);
        def.put("description", description);
        def.put("inputSchema", schema);
        def.put("annotations", annotations);
        return def;
    }
}
