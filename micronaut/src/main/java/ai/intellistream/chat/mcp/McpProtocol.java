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

import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wire-format constants and JSON-RPC 2.0 envelope builders for the Streamable HTTP MCP server.
 * Uses a standalone default {@link JsonMapper} without {@code LongIdSerializer} so JSON-RPC
 * numeric {@code id}s and integer tool fields stay JSON numbers.
 */
public final class McpProtocol {

    public static final JsonMapper WIRE_MAPPER = JsonMapper.createDefault();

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

    public static String negotiateVersion(@Nullable String requested) {
        if (requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested)) {
            return requested;
        }
        return LATEST_PROTOCOL_VERSION;
    }

    public static Map<String, Object> resultResponse(@Nullable Object id, Object result) {
        var out = new LinkedHashMap<String, Object>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    public static Map<String, Object> errorResponse(@Nullable Object id, int code, String message) {
        var err = new LinkedHashMap<String, Object>();
        err.put("code", code);
        err.put("message", message);
        var out = new LinkedHashMap<String, Object>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", err);
        return out;
    }

    public static Map<String, Object> toolTextResult(@Nullable String text, boolean isError) {
        var safeText = text == null ? "Request failed." : text;
        var out = new LinkedHashMap<String, Object>();
        out.put("content", List.of(Map.of("type", "text", "text", safeText)));
        out.put("isError", isError);
        return out;
    }

    public static Map<String, Object> toolJsonResult(JsonMapper mapper, Object payload) {
        return toolTextResult(writeJson(mapper, payload), false);
    }

    public static String writeJson(JsonMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static boolean hasValidId(JsonNode root) {
        if (!root.isObject()) return false;
        var idNode = root.get("id");
        if (idNode == null) {
            return true;
        }
        return idNode.isNull() || idNode.isString() || idNode.isNumber();
    }

    public static @Nullable Object extractId(JsonNode root) {
        var idNode = root.get("id");
        if (idNode == null || idNode.isNull()) {
            return null;
        }
        if (idNode.isString()) {
            return idNode.getStringValue();
        }
        if (idNode.isNumber()) {
            return idNode.getNumberValue();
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
