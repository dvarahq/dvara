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
 * Checks a tool's structured result against its {@code outputSchema}. MCP 2026-07-28: <i>"If an
 * output schema is provided: Servers MUST provide structured results that conform to this schema. Clients
 * SHOULD validate structured results against this schema."</i> The gateway is a client of the upstream.
 *
 * <p>It sits just inside routing (order 790), so it sees what the upstream returned before the injection
 * (650) and PII (600) filters rewrite it — a redacted value would otherwise fail a schema the upstream met.</p>
 *
 * <p>A successful result with no {@code structuredContent}, from a tool that declares an output schema, is a
 * violation too. A tool error ({@code isError: true}) is not checked: it carries a message, not a result.</p>
 *
 * <p>{@code output-action=FLAG} (the default) records the violation and returns the result. {@code BLOCK}
 * replaces it with a 502 {@code MCP_OUTPUT_SCHEMA_INVALID}: the upstream broke its contract.</p>
 */
public class McpToolOutputSchemaFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpToolOutputSchemaFilter.class);

    public static final String OUTPUT_INVALID = "MCP_OUTPUT_SCHEMA_INVALID";

    private final McpToolSchemaValidator validator;
    private final McpToolSchemaProperties properties;
    private final AuditWriter auditWriter;

    public McpToolOutputSchemaFilter(McpToolSchemaValidator validator, McpToolSchemaProperties properties,
                                     AuditWriter auditWriter) {
        this.validator = validator;
        this.properties = properties;
        this.auditWriter = auditWriter;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpResponse response = chain.doFilter(request);
        McpToolSchemaProperties.Action action = properties.effectiveOutputAction();
        if (action == McpToolSchemaProperties.Action.OFF || response == null
                || !"tools/call".equals(request.getOperation())
                || response.getHttpStatus() >= 400 || response.getErrorCode() != null) {
            return response;
        }
        Optional<McpToolDefinition> tool = McpToolSchemaDecisions.toolOf(request);
        if (tool.isEmpty() || tool.get().getOutputSchema() == null || tool.get().getOutputSchema().isEmpty()) {
            return response;
        }
        Map<String, Object> body = response.getBody();
        // Only a CallToolResult is checked; a REST upstream's own shape is not an MCP result.
        if (body == null || !(body.containsKey("content") || body.containsKey("structuredContent"))
                || Boolean.TRUE.equals(body.get("isError"))) {
            return response;
        }

        McpToolSchemaValidator.Outcome outcome;
        if (!body.containsKey("structuredContent")) {
            outcome = new McpToolSchemaValidator.Outcome(McpToolSchemaValidator.Status.INVALID, null,
                    List.of(new McpToolSchemaValidator.Violation("$", "structuredContent",
                            "the tool declares an output schema but returned no structuredContent")),
                    1, null);
        } else {
            outcome = validator.validate(tool.get().getOutputSchema(), body.get("structuredContent"));
        }
        if (outcome.status() == McpToolSchemaValidator.Status.VALID
                || outcome.status() == McpToolSchemaValidator.Status.NO_SCHEMA) {
            return response;
        }

        boolean block = action == McpToolSchemaProperties.Action.BLOCK;
        String rule = outcome.status() == McpToolSchemaValidator.Status.INVALID ? "output-schema" : "schema-unusable";
        McpToolSchemaDecisions.record(auditWriter, request, "output", block ? "DENY" : "FLAG", rule, outcome);
        log.warn("MCP tool {} on server {} returned a result that fails its output schema ({}): {}",
                request.getToolName(), request.getServerId(), block ? "refused" : "flagged",
                outcome.problem() != null ? outcome.problem() : outcome.violationCount() + " violation(s)");
        if (!block) {
            return response;
        }
        String message = "The result of tool '" + request.getToolName() + "' does not match its output schema: "
                + (outcome.problem() != null ? outcome.problem() : McpToolSchemaDecisions.describe(outcome));
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", "mcp_schema_error");
        error.put("code", OUTPUT_INVALID.toLowerCase());
        return McpResponse.builder()
                .httpStatus(502)
                .errorCode(OUTPUT_INVALID)
                .errorMessage(message)
                .errorMessageQuotesContent(true)
                .body(Map.of("error", error))
                .latencyMs(response.getLatencyMs())
                .responseBytes(response.getResponseBytes())
                .build();
    }

    @Override
    public int order() {
        // Just inside routing (800): the upstream's result as it returned it.
        return 790;
    }
}
