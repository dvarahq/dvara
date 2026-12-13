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
package com.dvarahq.mcp.core.file;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tool-call records of a gateway that runs alone, written to its audit record as {@value #EVENT} events: the
 * file audit chain on an open build, so each record is chained and checked with the rest.
 *
 * <p>Write only. The record is read from the audit file, not through this class: every find returns nothing and
 * {@link #count()} is zero.
 */
public class AuditChainMcpToolCallRepository implements McpToolCallRepository {

    /** The audit event each tool-call record is written as. */
    public static final String EVENT = "MCP_TOOL_CALL";

    private final AuditWriter auditWriter;

    public AuditChainMcpToolCallRepository(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    @Override
    public void save(McpToolCallRecord record) {
        Map<String, Object> payload = new LinkedHashMap<>();
        put(payload, "tool_call_id", record.getId());
        put(payload, "session_id", record.getSessionId());
        put(payload, "trace_id", record.getTraceId());
        put(payload, "server_id", record.getServerId());
        put(payload, "tool_name", record.getToolName());
        put(payload, "operation", record.getOperation());
        put(payload, "user_id", record.getUserId());
        put(payload, "policy_decision", record.getPolicyDecision());
        payload.put("http_status", record.getHttpStatus());
        payload.put("latency_ms", record.getLatencyMs());
        payload.put("response_bytes", record.getResponseBytes());
        payload.put("is_error", record.isError());
        put(payload, "error_code", record.getErrorCode());
        payload.put("pii_in_args", record.isPiiInArgs());
        payload.put("pii_in_response", record.isPiiInResponse());
        put(payload, "auth_mode", record.getAuthMode());
        put(payload, "delegation_mode", record.getDelegationMode());
        put(payload, "containment", record.getContainment());
        if (record.getTags() != null && !record.getTags().isEmpty()) {
            payload.put("tags", Map.copyOf(record.getTags()));
        }
        Instant at = record.getTimestamp() == null ? Instant.now() : record.getTimestamp();
        auditWriter.write(new AuditEvent(Ids.newId(), at, record.getWorkspaceId(), EVENT, payload));
    }

    private static void put(Map<String, Object> payload, String key, Object value) {
        if (value != null) {
            payload.put(key, value);
        }
    }

    @Override
    public List<McpToolCallRecord> findAll() {
        return List.of();
    }

    @Override
    public List<McpToolCallRecord> findByWorkspaceId(String workspaceId) {
        return List.of();
    }

    @Override
    public List<McpToolCallRecord> findBySessionId(String workspaceId, String sessionId) {
        return List.of();
    }

    @Override
    public List<McpToolCallRecord> findByServerId(String serverId) {
        return List.of();
    }

    @Override
    public List<McpToolCallRecord> findByToolName(String toolName) {
        return List.of();
    }

    @Override
    public List<McpToolCallRecord> findByTimestampBetween(Instant from, Instant to) {
        return List.of();
    }

    @Override
    public long count() {
        return 0;
    }
}
