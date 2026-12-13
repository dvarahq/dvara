/*
 * Copyright 2026 DVARA Labs, Inc.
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
package com.dvarahq.mcp.core.upstream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Synthesizes governed MCP tools from an inline OpenAPI document for the
 * {@code REST_BRIDGE} transport. One tool per operation (path × method): {@code operationId}
 * becomes the tool name (falling back to a derived {@code {method}_{path}}), and the path +
 * query parameters and JSON request body become the tool's {@code inputSchema} (a JSON Schema).
 *
 * <p>v1 common case only. Operations that use deferred features — file/multipart uploads —
 * are <em>skipped with a logged reason</em> (surfaced in {@link Result#skipped()}), never
 * silently dropped. {@code $ref} is resolved one level against {@code components/schemas};
 * deeper {@code oneOf}/{@code allOf} nesting is passed through as-is.
 *
 * <p>The mapper is a {@link YAMLMapper}: YAML is a JSON superset, so it parses both JSON and
 * YAML OpenAPI specs.
 */
public class OpenApiToolSynthesizer {

    private static final Logger log = LoggerFactory.getLogger(OpenApiToolSynthesizer.class);
    private static final YAMLMapper MAPPER = new YAMLMapper();
    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "delete", "patch");

    /** One synthesized tool: the MCP-facing name/schema plus the HTTP call template. */
    public record SynthesizedOperation(
            String toolName, String description, String method, String pathTemplate,
            List<String> pathParams, List<String> queryParams, boolean hasBody,
            Map<String, Object> inputSchema) {}

    /** Synthesis output: the exposed tools + the operations skipped (with reason). */
    public record Result(List<SynthesizedOperation> operations, List<String> skipped) {
        public SynthesizedOperation byToolName(String name) {
            return operations.stream().filter(o -> o.toolName().equals(name)).findFirst().orElse(null);
        }
    }

    private static final class SkipException extends RuntimeException {
        SkipException(String reason) { super(reason); }
    }

    public Result synthesize(String openApiSpec) {
        JsonNode root;
        try {
            root = MAPPER.readTree(openApiSpec);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid OpenAPI document: " + e.getMessage(), e);
        }
        if (root == null || !root.hasNonNull("paths")) {
            throw new IllegalArgumentException("OpenAPI document has no 'paths'");
        }
        JsonNode schemas = root.path("components").path("schemas");
        List<SynthesizedOperation> operations = new ArrayList<>();
        List<String> skipped = new ArrayList<>();

        var paths = root.get("paths").fields();
        while (paths.hasNext()) {
            var pathEntry = paths.next();
            String path = pathEntry.getKey();
            JsonNode pathItem = pathEntry.getValue();
            JsonNode pathLevelParams = pathItem.path("parameters");

            var methods = pathItem.fields();
            while (methods.hasNext()) {
                var methodEntry = methods.next();
                String method = methodEntry.getKey().toLowerCase(Locale.ROOT);
                if (!HTTP_METHODS.contains(method)) continue;
                String label = method.toUpperCase(Locale.ROOT) + " " + path;
                try {
                    operations.add(buildOperation(method, path, methodEntry.getValue(),
                            pathLevelParams, schemas, operations));
                } catch (SkipException se) {
                    log.info("REST_BRIDGE: skipping operation {} — {}", label, se.getMessage());
                    skipped.add(label + " (" + se.getMessage() + ")");
                }
            }
        }
        log.info("REST_BRIDGE: synthesized {} of {} operations ({} skipped)",
                operations.size(), operations.size() + skipped.size(), skipped.size());
        return new Result(operations, skipped);
    }

    private SynthesizedOperation buildOperation(String method, String path, JsonNode op,
                                                JsonNode pathLevelParams, JsonNode schemas,
                                                List<SynthesizedOperation> soFar) {
        String toolName = uniqueName(toolName(op, method, path), soFar);
        String description = op.path("summary").asText(op.path("description").asText(toolName));

        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        List<String> pathParams = new ArrayList<>();
        List<String> queryParams = new ArrayList<>();

        // Path- and operation-level parameters (path + query only; header/cookie are ignored).
        for (JsonNode params : List.of(pathLevelParams, op.path("parameters"))) {
            if (!params.isArray()) continue;
            for (JsonNode p : params) {
                String in = p.path("in").asText();
                String name = p.path("name").asText();
                if (name.isEmpty()) continue;
                if (!"path".equals(in) && !"query".equals(in)) continue;
                JsonNode schema = resolve(p.path("schema"), schemas);
                properties.put(name, schema.isMissingNode() ? Map.of("type", "string") : toMap(schema));
                if (p.path("required").asBoolean(false) || "path".equals(in)) required.add(name);
                if ("path".equals(in)) pathParams.add(name); else queryParams.add(name);
            }
        }

        // JSON request body: merge its object schema properties into the tool input (flattened).
        boolean hasBody = false;
        JsonNode requestBody = op.path("requestBody");
        if (requestBody.hasNonNull("content")) {
            JsonNode content = requestBody.get("content");
            if (content.has("multipart/form-data") || content.has("application/octet-stream")) {
                throw new SkipException("file/multipart upload not supported in v1");
            }
            JsonNode json = content.path("application/json").path("schema");
            if (!json.isMissingNode()) {
                JsonNode bodySchema = resolve(json, schemas);
                if (hasBinary(bodySchema)) throw new SkipException("binary request body not supported in v1");
                hasBody = true;
                JsonNode bodyProps = bodySchema.path("properties");
                if (bodyProps.isObject()) {
                    var it = bodyProps.fields();
                    while (it.hasNext()) {
                        var f = it.next();
                        properties.putIfAbsent(f.getKey(), toMap(resolve(f.getValue(), schemas)));
                    }
                    for (JsonNode r : bodySchema.path("required")) {
                        if (!required.contains(r.asText())) required.add(r.asText());
                    }
                } else {
                    // Non-object body (array / primitive): expose as a single "body" argument.
                    properties.put("body", toMap(bodySchema));
                    if (requestBody.path("required").asBoolean(false)) required.add("body");
                }
            } else if (!content.isEmpty()) {
                throw new SkipException("non-JSON request body not supported in v1");
            }
        }

        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", properties);
        if (!required.isEmpty()) inputSchema.put("required", required);

        return new SynthesizedOperation(toolName, description, method, path,
                pathParams, queryParams, hasBody, inputSchema);
    }

    private static String toolName(JsonNode op, String method, String path) {
        String opId = op.path("operationId").asText("");
        if (!opId.isBlank()) return sanitize(opId);
        // Derived {method}_{path}: strip braces, collapse separators to underscores.
        String p = path.replaceAll("[{}]", "").replaceAll("[^A-Za-z0-9]+", "_");
        p = p.replaceAll("^_+|_+$", "");
        return sanitize(method + "_" + p);
    }

    private static String sanitize(String name) {
        String s = name.replaceAll("[^A-Za-z0-9_.-]", "_");
        return s.isBlank() ? "op" : s;
    }

    private static String uniqueName(String base, List<SynthesizedOperation> soFar) {
        String name = base;
        int i = 2;
        while (existing(name, soFar)) name = base + "_" + i++;
        return name;
    }

    private static boolean existing(String name, List<SynthesizedOperation> soFar) {
        return soFar.stream().anyMatch(o -> o.toolName().equals(name));
    }

    /** Resolve a single {@code $ref} into components/schemas; deeper nesting is passed through. */
    private static JsonNode resolve(JsonNode node, JsonNode schemas) {
        if (node != null && node.hasNonNull("$ref")) {
            String ref = node.get("$ref").asText();
            String prefix = "#/components/schemas/";
            if (ref.startsWith(prefix) && schemas != null) {
                JsonNode target = schemas.path(ref.substring(prefix.length()));
                if (!target.isMissingNode()) return target;
            }
        }
        return node == null ? MAPPER.createObjectNode() : node;
    }

    private static boolean hasBinary(JsonNode schema) {
        if ("binary".equals(schema.path("format").asText())) return true;
        JsonNode props = schema.path("properties");
        if (props.isObject()) {
            for (JsonNode p : props) {
                if ("binary".equals(p.path("format").asText())) return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(JsonNode node) {
        if (node == null || node.isMissingNode() || !node.isObject()) {
            return Map.of("type", "string");
        }
        return MAPPER.convertValue((ObjectNode) node, Map.class);
    }
}
