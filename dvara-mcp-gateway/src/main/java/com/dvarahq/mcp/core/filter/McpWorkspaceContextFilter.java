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

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP filter (order 300) that validates workspace context, rejects SUSPENDED workspaces, and enriches MDC
 * for downstream logging.
 *
 * <p><b>The suspension check is here because it was nowhere.</b> {@code WorkspaceStatusFilter}
 * enforces {@code SUSPENDED} on the LLM plane only; this filter and {@code McpAuthFilter} checked the
 * API <em>key's</em> status and never loaded the workspace, so a suspended workspace with a live key kept
 * making tool calls. Of the three planes that was the worst one to leave running: MCP is the plane
 * that reaches <em>outward</em>, to arbitrary registered upstreams, so the blast radius of the gap was
 * not confined to us.
 *
 * <p>It failed in the direction that looks fine — the control plane showed SUSPENDED, {@code /v1/*} returned
 * 403, {@code WORKSPACE_SUSPENDED_BLOCK} events appeared, and {@code mcp_tool_calls} kept accruing rows.
 *
 * <p><b>Order 300 is load-bearing:</b> ahead of registry (400), budget (450), policy (500) and routing
 * (800), so a suspended workspace is refused before anything reaches an upstream server, and without
 * paying the rest of the chain.
 *
 * <p><b>No private cache here, deliberately.</b> {@code WorkspaceStatusFilter} keeps its own 60-second
 * per-workspace map on top of {@code CachingWorkspaceRepository}'s 60 seconds, so a suspend can take ~2
 * minutes to bite on the LLM plane, and that map has no eviction hook. Copying it would inherit the
 * lag and double the number of places a stale workspace can hide. Reading through the repository leaves
 * one cache to reason about and makes the proxies react faster than the plane this was copied from —
 * which is the right direction for a containment control.
 *
 * <p><b>A lookup failure does not fail closed.</b> An unreachable repository returns nothing here and
 * the request proceeds, matching {@code WorkspaceStatusFilter}'s own miss behaviour: suspension is rare
 * and a database blip is not, so turning one into a fleet-wide MCP outage trades a large certain cost
 * against a small uncertain one. The deny-list channel is the control that fails closed.
 */
public class McpWorkspaceContextFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpWorkspaceContextFilter.class);

    /** The event the LLM plane's {@code WorkspaceStatusFilter} writes for a request it refuses. */
    public static final String BLOCK_EVENT = "WORKSPACE_SUSPENDED_BLOCK";

    private final WorkspaceRepository workspaces;

    /** Where a refused request is recorded. Null records nothing; the refusal does not depend on it. */
    private AuditWriter auditWriter;

    public McpWorkspaceContextFilter(WorkspaceRepository workspaces) {
        this.workspaces = workspaces;
    }

    public void setAuditWriter(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        String workspaceId = request.getWorkspaceId();

        if (workspaceId == null || workspaceId.isBlank()) {
            log.warn("MCP request rejected: missing or blank workspaceId, serverId={}", request.getServerId());
            // The MCP envelope and a lower-case code, as every other MCP refusal. The registry API
            // answers the same case with the same code.
            String message = "Workspace context is required for MCP requests";
            return McpResponse.builder()
                    .httpStatus(403)
                    .errorCode("mcp_workspace_required")
                    .errorMessage(message)
                    .body(Map.of("error", Map.of(
                            "message", message,
                            "type", "mcp_error",
                            "code", "mcp_workspace_required")))
                    .build();
        }

        Workspace suspended = suspendedWorkspace(workspaceId);
        if (suspended != null) {
            log.warn("MCP request rejected: workspace {} is SUSPENDED, serverId={} trace_id={}",
                    workspaceId, request.getServerId(), request.getTraceId());
            writeBlockEvent(request, suspended);
            // The MCP envelope, as every other MCP refusal: type mcp_error, a lowercase code and the trace id.
            // This one carried an uppercase code and neither, so a client branching on error.type did not see it.
            String message = "Workspace is suspended";
            return McpResponse.builder()
                    .httpStatus(403)
                    .errorCode("mcp_workspace_suspended")
                    .errorMessage(message)
                    .body(Map.of("error", Map.of(
                            "message", message,
                            "type", "mcp_error",
                            "code", "mcp_workspace_suspended",
                            "trace_id", request.getTraceId() != null ? request.getTraceId() : "")))
                    .build();
        }

        MDC.put("workspace_id", workspaceId);
        try {
            return chain.doFilter(request);
        } finally {
            MDC.remove("workspace_id");
        }
    }

    /** The workspace when it is suspended, or null. */
    private Workspace suspendedWorkspace(String workspaceId) {
        try {
            return workspaces.findById(workspaceId)
                    .filter(w -> WorkspaceStatus.SUSPENDED.equals(w.getStatus()))
                    .orElse(null);
        } catch (RuntimeException e) {
            // See the class note: a lookup failure lets the request through rather than turning a
            // database blip into an MCP outage for every workspace.
            log.warn("Could not read status for workspace {}, allowing: {}", workspaceId, e.toString());
            return null;
        }
    }

    /**
     * {@code WORKSPACE_SUSPENDED_BLOCK}, one per refused request, as the LLM plane writes it — so a suspended
     * workspace whose agents keep calling tools leaves a trail. The payload carries the LLM plane's {@code reason}
     * and says which plane and server were refused. Best-effort: the 403 is the contract, the record is not allowed
     * to break it.
     */
    private void writeBlockEvent(McpRequest request, Workspace workspace) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reason", suspendedReason(workspace));
            payload.put("plane", "mcp");
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    BLOCK_EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", BLOCK_EVENT, e.getMessage());
        }
    }

    /** The suspension reason from {@code metadata.suspendedReason}, or {@code manual}, as the LLM plane records it. */
    public static String suspendedReason(Workspace workspace) {
        Map<String, Object> metadata = workspace.getMetadata();
        if (metadata != null && metadata.get("suspendedReason") instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return "manual";
    }

    @Override
    public int order() {
        return 300;
    }
}
