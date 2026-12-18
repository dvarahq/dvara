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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.schema.McpToolSchemaDecisions;
import com.dvarahq.mcp.core.schema.McpToolSchemaProperties;
import com.dvarahq.mcp.core.schema.McpToolSchemaValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Checks {@code tools/call} arguments against the tool's {@code inputSchema} — JSON Schema 2020-12
 * unless the schema names another dialect — after the registry has resolved the server (400) and before
 * policy (500), so an argument-level policy predicate evaluates arguments already known to be the shape
 * the tool declared.
 *
 * <p>With {@code input-action=BLOCK} (the default) a non-conforming call is refused with
 * {@code MCP_ARGS_SCHEMA_INVALID}, 400, naming each violation, and never reaches policy or the upstream. On
 * the native endpoint it comes back as a tool result with {@code isError: true}, which is what MCP says an
 * input validation error is, so a model can correct its arguments and retry. A tool whose schema cannot be
 * used — an unsupported dialect, an unresolvable {@code $ref} — is refused with
 * {@code MCP_TOOL_SCHEMA_UNSUPPORTED}: MCP asks that such a schema be rejected, not treated as permissive.
 * With {@code FLAG} both are recorded and the call proceeds.</p>
 *
 * <p>Either way the decision is recorded as an {@code MCP_TOOL_SCHEMA_VIOLATION} event. A tool with no
 * schema, or a call to a tool the catalog does not list, is not checked.</p>
 */
public class McpToolInputSchemaFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpToolInputSchemaFilter.class);

    public static final String ARGS_INVALID = "MCP_ARGS_SCHEMA_INVALID";
    public static final String SCHEMA_UNSUPPORTED = "MCP_TOOL_SCHEMA_UNSUPPORTED";

    private final McpToolSchemaValidator validator;
    private final McpToolSchemaProperties properties;
    private final AuditWriter auditWriter;

    public McpToolInputSchemaFilter(McpToolSchemaValidator validator, McpToolSchemaProperties properties,
                                    AuditWriter auditWriter) {
        this.validator = validator;
        this.properties = properties;
        this.auditWriter = auditWriter;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpToolSchemaProperties.Action action = properties.effectiveInputAction();
        if (action == McpToolSchemaProperties.Action.OFF || !"tools/call".equals(request.getOperation())) {
            return chain.doFilter(request);
        }
        Optional<McpToolDefinition> tool = McpToolSchemaDecisions.toolOf(request);
        if (tool.isEmpty() || tool.get().getInputSchema() == null || tool.get().getInputSchema().isEmpty()) {
            return chain.doFilter(request);
        }

        McpToolSchemaValidator.Outcome outcome = validator.validate(tool.get().getInputSchema(), arguments(request));
        boolean block = action == McpToolSchemaProperties.Action.BLOCK;
        switch (outcome.status()) {
            case VALID, NO_SCHEMA -> {
                if (outcome.status() == McpToolSchemaValidator.Status.VALID) {
                    request.setArgumentsSchemaValid(Boolean.TRUE);
                }
                return chain.doFilter(request);
            }
            case INVALID -> {
                McpToolSchemaDecisions.record(auditWriter, request, "input", block ? "DENY" : "FLAG",
                        "input-schema", outcome);
                if (block) {
                    log.info("MCP arguments refused by input schema: server={} tool={} violations={} trace_id={}",
                            request.getServerId(), request.getToolName(), outcome.violationCount(),
                            request.getTraceId());
                    return refusal(ARGS_INVALID, "Arguments do not match the input schema of tool '"
                            + request.getToolName() + "': " + McpToolSchemaDecisions.describe(outcome), outcome);
                }
                request.setArgumentsSchemaValid(Boolean.FALSE);
                return chain.doFilter(request);
            }
            default -> {
                McpToolSchemaDecisions.record(auditWriter, request, "input", block ? "DENY" : "FLAG",
                        "schema-unusable", outcome);
                log.warn("MCP tool {} on server {} has an input schema that cannot be used: {}",
                        request.getToolName(), request.getServerId(), outcome.problem());
                if (block) {
                    return refusal(SCHEMA_UNSUPPORTED, "The input schema of tool '" + request.getToolName()
                            + "' cannot be used, so its arguments cannot be validated: " + outcome.problem(), outcome);
                }
                return chain.doFilter(request);
            }
        }
    }

    @Override
    public int order() {
        // After the registry (400), session kill (420), cap (440) and budget (450); before policy (500).
        return 480;
    }

    /** A tool call a model asks for in sampling gets this check too, as a {@code tools/call} of that tool would. */
    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    /**
     * The call's arguments: {@code body.arguments}. A REST_BRIDGE call may send them flat, as its connector
     * accepts; anything else without {@code arguments} is validated as no arguments, which is what the
     * upstream will receive.
     */
    @SuppressWarnings("unchecked")
    static Object arguments(McpRequest request) {
        Map<String, Object> body = request.getBody() != null ? request.getBody() : Map.of();
        if (body.containsKey("arguments")) {
            Object args = body.get("arguments");
            return args == null ? Map.of() : args;
        }
        if (request.getResolvedServer() != null && request.getResolvedServer().getTransport() == McpTransport.REST_BRIDGE) {
            Map<String, Object> flat = new LinkedHashMap<>(body);
            flat.remove("name");
            return flat;
        }
        return Map.of();
    }

    private static McpResponse refusal(String code, String message, McpToolSchemaValidator.Outcome outcome) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", "mcp_schema_error");
        error.put("code", code.toLowerCase());
        List<Map<String, Object>> violations = McpToolSchemaDecisions.violationsForCaller(outcome);
        if (!violations.isEmpty()) {
            error.put("violations", violations);
        }
        return McpResponse.builder()
                .httpStatus(400)
                .errorCode(code)
                .errorMessage(message)
                .body(Map.of("error", error))
                .build();
    }
}
