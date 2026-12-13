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
package com.dvarahq.mcp.core.projection;

import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.schema.McpToolSchemaDecisions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Keeps only the fields of a tool result the workspace said a tool needs (OWASP MCP10). Rules:
 * {@link McpResponseProjection}.
 *
 * <p>Order 780: inside the output-schema check (790), which must see the result as the server sent it, and outside
 * the injection (650) and PII (600) scans, so they scan what the caller will receive. What it did goes on the
 * request ({@link McpRequest#getResponseProjection()}), and {@code MCP_TOOL_RESULT} records it: field names and
 * counts, never a value. A key that neither the tool's output schema nor the keep-list names is written as
 * {@code *}, since a server can key a map by data.</p>
 *
 * <p>What it projects, on a successful {@code tools/call}: {@code structuredContent}, and each text block of
 * {@code content} that holds a JSON object or array (the copy of the structured result the specification asks
 * servers to send). A text block that is not JSON cannot be projected; it is left as it is and counted. A result
 * with neither {@code content} nor {@code structuredContent} is a REST server's own JSON, and is projected
 * whole. A tool error ({@code isError: true}) carries a message, not a result, and is left alone.</p>
 */
public class McpResponseProjectionFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpResponseProjectionFilter.class);

    private final WorkspaceRepository workspaces;

    /** @param workspaces where a workspace's keys are read; null leaves every result as it is */
    public McpResponseProjectionFilter(WorkspaceRepository workspaces) {
        this.workspaces = workspaces;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpResponse response = chain.doFilter(request);
        if (response == null || !"tools/call".equals(request.getOperation())
                || response.getHttpStatus() < 200 || response.getHttpStatus() >= 300
                || response.getErrorCode() != null || response.getBody() == null
                || Boolean.TRUE.equals(response.getBody().get("isError"))) {
            return response;
        }
        Map<String, Object> settings = settings(request.getWorkspaceId());
        McpResponseProjection.Mode mode = McpResponseProjection.mode(settings.get(McpResponseProjection.MODE_KEY));
        if (mode == McpResponseProjection.Mode.OFF) {
            return response;
        }
        List<String> fields = McpResponseProjection.fieldsFor(settings.get(McpResponseProjection.TOOLS_KEY),
                request.getServerId(), request.getToolName());
        Map<String, Object> schema = McpToolSchemaDecisions.toolOf(request)
                .map(McpToolDefinition::getOutputSchema)
                .filter(s -> !s.isEmpty())
                .orElse(null);

        Map<String, Object> body = response.getBody();
        boolean mcpResult = body.containsKey("content") || body.containsKey("structuredContent");
        Object structured = mcpResult ? body.get("structuredContent") : body;

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("mcp_response_projection", mode.name().toLowerCase(Locale.ROOT));

        // Only names the schema or the keep-list gives are written; any other key may be data and is written as *.
        McpResponseProjection.Declared declared = McpResponseProjection.Declared.of(schema, fields);
        if (mode == McpResponseProjection.Mode.DISCOVER) {
            McpResponseProjection.Paths observed = new McpResponseProjection.Paths();
            McpResponseProjection.observe(structured, declared, observed);
            putNames(record, "mcp_response_fields", observed);
            record.put("mcp_response_fields_count", observed.count());
        }
        if (schema != null && structured != null) {
            // The sync pins the output schema with the tool; fields outside it mean the server returns more than it
            // declared, or its shape has moved. A signal on its own, whatever the projection does.
            McpResponseProjection.Paths undeclared = new McpResponseProjection.Paths();
            McpResponseProjection.undeclared(structured, schema, declared, undeclared);
            if (!undeclared.isEmpty()) {
                putNames(record, "mcp_response_undeclared_fields", undeclared);
                record.put("mcp_response_undeclared_fields_count", undeclared.count());
            }
        }
        if (fields == null) {
            request.setResponseProjection(record);
            return response;
        }

        McpResponseProjection.Paths stripped = new McpResponseProjection.Paths();
        McpResponseProjection.Paths keptRequired = new McpResponseProjection.Paths();
        Object projectedStructured = structured;
        if (structured != null) {
            McpResponseProjection.Outcome outcome = McpResponseProjection.project(structured, fields, schema);
            projectedStructured = outcome.value();
            stripped.addAll(outcome.stripped());
            keptRequired.addAll(outcome.keptRequired());
        }
        List<Object> projectedContent = null;
        int unchangedText = 0;
        if (mcpResult && body.get("content") instanceof List<?> content) {
            projectedContent = new ArrayList<>(content.size());
            for (Object block : content) {
                Object parsed = jsonText(block);
                if (parsed == null) {
                    if (block instanceof Map<?, ?> b && "text".equals(b.get("type"))) {
                        unchangedText++;
                    }
                    projectedContent.add(block);
                    continue;
                }
                McpResponseProjection.Outcome outcome = McpResponseProjection.project(parsed, fields, schema);
                stripped.addAll(outcome.stripped());
                keptRequired.addAll(outcome.keptRequired());
                Map<String, Object> copy = new LinkedHashMap<>(castMap(block));
                copy.put("text", toJson(outcome.value(), ((Map<?, ?>) block).get("text").toString()));
                projectedContent.add(copy);
            }
        }

        String verb = mode == McpResponseProjection.Mode.ENFORCE ? "stripped" : "would_strip";
        putNames(record, "mcp_response_fields_" + verb, stripped);
        record.put("mcp_response_fields_" + verb + "_count", stripped.count());
        if (!keptRequired.isEmpty()) {
            putNames(record, "mcp_response_fields_kept_required", keptRequired);
        }
        if (unchangedText > 0) {
            record.put("mcp_response_text_blocks_unprojected", unchangedText);
        }
        request.setResponseProjection(record);

        if (mode != McpResponseProjection.Mode.ENFORCE || stripped.isEmpty()) {
            return response;
        }
        Map<String, Object> newBody;
        if (mcpResult) {
            newBody = new LinkedHashMap<>(body);
            if (body.containsKey("structuredContent")) {
                newBody.put("structuredContent", projectedStructured);
            }
            if (projectedContent != null) {
                newBody.put("content", projectedContent);
            }
        } else {
            newBody = castMap(projectedStructured);
        }
        log.debug("MCP tool {} on server {}: removed {} field(s) from the result", request.getToolName(),
                request.getServerId(), stripped.count());
        return copyWithBody(response, newBody);
    }

    @Override
    public int order() {
        // Inside the output-schema check (790), outside injection (650) and PII (600).
        return 780;
    }

    private Map<String, Object> settings(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return Map.of();
        }
        try {
            return workspaces.findById(workspaceId).map(Workspace::governanceSettings).orElse(Map.of());
        } catch (RuntimeException e) {
            // Unreadable, nothing is projected: the default is unchanged behaviour.
            log.warn("Could not read the response projection settings of workspace {}: {}", workspaceId,
                    e.toString());
            return Map.of();
        }
    }

    /** The JSON object or array a text block holds, or null. */
    private static Object jsonText(Object block) {
        if (!(block instanceof Map<?, ?> b) || !"text".equals(b.get("type")) || !(b.get("text") instanceof String t)) {
            return null;
        }
        String s = t.strip();
        if (!(s.startsWith("{") && s.endsWith("}")) && !(s.startsWith("[") && s.endsWith("]"))) {
            return null;
        }
        try {
            return JsonMapper.instance().readValue(s, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String toJson(Object value, String fallback) {
        try {
            return JsonMapper.instance().writeValueAsString(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * The recorded paths, at most {@link McpResponseProjection#MAX_RECORDED_FIELDS}, and their number when more. A
     * path that is not one of the declared names stands for every key at its place, so the record can list fewer
     * paths than the result had fields; the counts say how many there were.
     */
    private static void putNames(Map<String, Object> record, String key, McpResponseProjection.Paths paths) {
        TreeSet<String> names = paths.names();
        record.put(key, McpResponseProjection.capped(names));
        if (names.size() > McpResponseProjection.MAX_RECORDED_FIELDS) {
            record.put(key + "_total", names.size());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    /** A copy of the response with another body; every other field as it was, including ones added later. */
    private static McpResponse copyWithBody(McpResponse r, Map<String, Object> body) {
        McpResponse copy = new McpResponse();
        BeanUtils.copyProperties(r, copy);
        copy.setBody(body);
        return copy;
    }
}
