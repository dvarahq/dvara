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
package com.dvarahq.mcp.core.schema;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What the two tool-schema filters share: finding the tool a call names, and recording a schema decision.
 *
 * <p>A violation is a governance decision, so it is recorded as one: an {@code MCP_TOOL_SCHEMA_VIOLATION}
 * audit event with {@code policy_decision} ({@code DENY} or {@code FLAG}), {@code policy_id}
 * {@code mcp-tool-schema} and a {@code rule_id} naming the check. It holds each violation's path and
 * keyword, never the validator's sentence, which can quote the argument value — arguments may carry
 * personal data, and the PII filter has not seen them yet.</p>
 */
public final class McpToolSchemaDecisions {

    private static final Logger log = LoggerFactory.getLogger(McpToolSchemaDecisions.class);

    public static final String EVENT_TYPE = "MCP_TOOL_SCHEMA_VIOLATION";
    public static final String POLICY_ID = "mcp-tool-schema";

    private McpToolSchemaDecisions() {
    }

    /** The catalog entry for the tool this call names, from the server the registry filter resolved. */
    public static Optional<McpToolDefinition> toolOf(McpRequest request) {
        if (request.getResolvedServer() == null || request.getResolvedServer().getToolCatalog() == null
                || request.getToolName() == null) {
            return Optional.empty();
        }
        return request.getResolvedServer().getToolCatalog().stream()
                .filter(t -> request.getToolName().equals(t.getName()))
                .findFirst();
    }

    /** Human-readable violations for the caller: at most the validator's cap, then a count. */
    public static String describe(McpToolSchemaValidator.Outcome outcome) {
        StringBuilder text = new StringBuilder();
        for (McpToolSchemaValidator.Violation v : outcome.violations()) {
            if (!text.isEmpty()) {
                text.append("; ");
            }
            text.append(v.message() != null ? v.message() : v.path() + " (" + v.keyword() + ")");
        }
        int more = outcome.violationCount() - outcome.violations().size();
        if (more > 0) {
            text.append("; and ").append(more).append(" more");
        }
        return text.toString();
    }

    public static List<Map<String, Object>> violationsForCaller(McpToolSchemaValidator.Outcome outcome) {
        return outcome.violations().stream()
                .map(v -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("path", v.path());
                    m.put("keyword", v.keyword());
                    m.put("message", v.message());
                    return m;
                })
                .toList();
    }

    public static void record(AuditWriter auditWriter, McpRequest request, String direction, String decision,
                              String ruleId, McpToolSchemaValidator.Outcome outcome) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("direction", direction);
            payload.put("policy_decision", decision);
            payload.put("policy_id", POLICY_ID);
            payload.put("rule_id", ruleId);
            if (outcome.dialect() != null) {
                payload.put("schema_dialect", outcome.dialect());
            }
            payload.put("violation_count", outcome.violationCount());
            if (!outcome.violations().isEmpty()) {
                payload.put("violations", outcome.violations().stream()
                        .map(v -> Map.<String, Object>of("path", String.valueOf(v.path()),
                                "keyword", String.valueOf(v.keyword())))
                        .toList());
            }
            if (outcome.problem() != null) {
                payload.put("schema_problem", outcome.problem());
            }
            payload.put("trace_id", request.getTraceId());
            if (request.getSessionId() != null) {
                payload.put("session_id", request.getSessionId());
            }
            if (request.getUserId() != null) {
                payload.put("user_id", request.getUserId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), EVENT_TYPE, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", EVENT_TYPE, e.getMessage());
        }
    }
}
