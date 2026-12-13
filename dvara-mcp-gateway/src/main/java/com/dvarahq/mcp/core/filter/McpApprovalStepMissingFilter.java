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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Refuses an MCP call that must wait for a person when the gateway has no approval step.
 *
 * <p>Human approval comes from an approvals add-on: its filter holds a call at order 550. Without
 * the add-on nothing holds the call, so a call a rule says must wait would simply run. This filter takes that place:
 * a call {@link McpApprovalHolds} holds is refused with {@value #CODE} (403) and {@value #EVENT} is written. The tool is
 * never called. It never holds a call itself.
 *
 * <p>With the add-on installed this filter lets every call through: the add-on's filter decides.
 */
public class McpApprovalStepMissingFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpApprovalStepMissingFilter.class);

    /** The error code of a call refused because no approval step is installed. */
    public static final String CODE = "MCP_APPROVAL_NOT_INSTALLED";
    /** The audit event written for such a call. */
    public static final String EVENT = "MCP_APPROVAL_NOT_INSTALLED";
    /** What the caller is told. */
    public static final String MESSAGE = "Tool call refused: it needs a person's approval, but this gateway has no "
            + "approval step installed";

    private final McpApprovalHolds holds;
    private final AuditWriter auditWriter;
    private final boolean approvalStepInstalled;

    /**
     * @param holds                 the rules that hold a call
     * @param auditWriter           where the refusal is recorded, or null
     * @param approvalStepInstalled whether the approvals add-on is installed; then this filter does nothing
     */
    public McpApprovalStepMissingFilter(McpApprovalHolds holds, AuditWriter auditWriter,
                                        boolean approvalStepInstalled) {
        this.holds = holds;
        this.auditWriter = auditWriter;
        this.approvalStepInstalled = approvalStepInstalled;
    }

    /** Whether the approvals add-on is installed, so that this filter lets every call through. */
    public boolean approvalStepInstalled() {
        return approvalStepInstalled;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (approvalStepInstalled || request.isTaskApprovalChecked()) {
            // A task call was checked by the task rules, which refuse one whose tool needs approval.
            return chain.doFilter(request);
        }
        Set<String> matched = holds.of(request);
        if (matched.isEmpty()) {
            return chain.doFilter(request);
        }
        record(auditWriter, request, matched);
        log.warn("MCP {} refused in workspace {} (server {}, tool {}): it needs approval {} and no approval step is "
                        + "installed", request.getOperation(), request.getWorkspaceId(), request.getServerId(),
                request.getToolName(), matched);
        throw new GatewayException(CODE, MESSAGE, Map.<String, Object>of("matched_rules", matched.toString()));
    }

    /** Writes {@value #EVENT} for a refused call. An audit failure does not let the call through. */
    static void record(AuditWriter auditWriter, McpRequest request, Set<String> matched) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            payload.put("tool_name", request.getToolName());
            payload.put("session_id", request.getSessionId());
            payload.put("trace_id", request.getTraceId());
            payload.put("user_id", request.getUserId());
            if (request.getTaskRef() != null) {
                payload.put("task_ref", request.getTaskRef());
            }
            payload.put("matched_rules", matched.toString());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), EVENT, payload));
        } catch (RuntimeException e) {
            log.warn("Failed to write {} audit event: {}", EVENT, e.getMessage());
        }
    }

    @Override
    public int order() {
        // Where the add-on's approval filter would hold the call: after provenance (530) and session risk (535).
        return 550;
    }
}
