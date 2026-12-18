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
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.net.ResponseLimits;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Refuses a {@code tools/call} whose arguments are larger than the MCP plane's limit.
 *
 * <p>A tool call's arguments are written by a model or a client, and the gateway scans them for PII, checks them
 * against the tool's schema, hands them to policy and forwards them. Without a limit an argument of any size went
 * through all of that. The A2A plane has {@code a2a.limits.max-message-length} and the LLM plane
 * {@code guardrail.max-message-length}; this is the MCP plane's.</p>
 *
 * <p>The size is the arguments' JSON in UTF-8 bytes, the form the upstream receives. The limit is
 * {@code dvara.mcp-gateway.limits.max-arguments-bytes} (default {@value #DEFAULT_MAX_ARGUMENTS_BYTES}); a workspace
 * replaces it with {@value #WORKSPACE_KEY} in its metadata. A workspace value that is not a positive whole number is
 * ignored, so a typo never turns the limit off; a fleet value of zero or less does.</p>
 *
 * <p>Order 410: after the key, the workspace and the server are resolved, and before the input schema (480), policy
 * (500), the PII scan (600) and the upstream. A refused call answers {@code 413} {@value #CODE}, on the native surface
 * as a JSON-RPC error that carries the code. It is recorded as a DENY: an {@value #AUDIT_EVENT} audit event and a
 * tool-call row with {@code policy_decision = DENY}. The arguments themselves are never recorded.</p>
 */
public class McpArgumentsSizeFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpArgumentsSizeFilter.class);

    public static final String CODE = "MCP_ARGUMENTS_TOO_LARGE";
    public static final String AUDIT_EVENT = "MCP_ARGUMENTS_TOO_LARGE";
    /** The workspace metadata key that replaces the fleet limit ({@link McpArgumentsSizeSettings}, the contract). */
    public static final String WORKSPACE_KEY = McpArgumentsSizeSettings.WORKSPACE_KEY;
    /** 1 MiB: far more than a tool call needs to name what it acts on, small enough to scan and forward quickly. */
    public static final long DEFAULT_MAX_ARGUMENTS_BYTES = McpArgumentsSizeSettings.DEFAULT_MAX_ARGUMENTS_BYTES;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final long fleetLimit;
    private final WorkspaceRepository workspaces;
    private final AuditWriter auditWriter;
    private final McpToolCallRepository toolCalls;

    /**
     * @param fleetLimit  the fleet limit in bytes; zero or less turns the limit off
     * @param workspaces  where a workspace's own limit is read; null uses the fleet limit for every workspace
     * @param auditWriter where the refusal is audited; null writes none
     * @param toolCalls   where the refused call's row goes; null records none
     */
    public McpArgumentsSizeFilter(long fleetLimit, WorkspaceRepository workspaces, AuditWriter auditWriter,
                                  McpToolCallRepository toolCalls) {
        this.fleetLimit = fleetLimit;
        this.workspaces = workspaces;
        this.auditWriter = auditWriter;
        this.toolCalls = toolCalls;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (!"tools/call".equals(request.getOperation())) {
            return chain.doFilter(request);
        }
        long limit = limitFor(request.getWorkspaceId());
        if (limit <= 0) {
            return chain.doFilter(request);
        }
        long size = jsonBytes(McpToolInputSchemaFilter.arguments(request));
        if (size <= limit) {
            return chain.doFilter(request);
        }

        request.setPolicyDecision("DENY");
        String message = "The tool call's arguments are " + size + " bytes, more than the gateway's limit of "
                + limit + " bytes, so the call was refused.";
        log.info("MCP arguments refused as too large: server={} tool={} bytes={} limit={} trace_id={}",
                request.getServerId(), request.getToolName(), size, limit, request.getTraceId());
        McpResponse refused = McpResponse.builder()
                .httpStatus(413)
                .errorCode(CODE)
                .errorMessage(message)
                .body(Map.of("error", Map.of(
                        "message", message,
                        "type", "mcp_error",
                        "code", CODE.toLowerCase(Locale.ROOT))))
                .latencyMs(0)
                .responseBytes(0)
                .build();
        audit(request, size, limit);
        record(request, refused);
        return refused;
    }

    @Override
    public int order() {
        return 410;
    }

    /** A tool call a model asks for in sampling gets this check too, as a {@code tools/call} of that tool would. */
    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    /** The workspace's own limit where it sets a positive whole number, otherwise the fleet limit. */
    long limitFor(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return fleetLimit;
        }
        try {
            Long own = workspaces.findById(workspaceId)
                    .map(Workspace::governanceSettings)
                    .map(settings -> ResponseLimits.positive(settings.get(WORKSPACE_KEY)))
                    .orElse(null);
            return own != null ? own : fleetLimit;
        } catch (RuntimeException e) {
            log.warn("Could not read the arguments limit of workspace {}; the fleet limit applies: {}",
                    workspaceId, e.toString());
            return fleetLimit;
        }
    }

    /**
     * What is wrong with a workspace's arguments limit, for a save or an import that should refuse it: a present value
     * must be a positive whole number of bytes. Empty when there is nothing wrong.
     */
    public static List<String> problems(Map<String, Object> settings) {
        return McpArgumentsSizeSettings.problems(settings);
    }

    /** The UTF-8 length of {@code value} as JSON, counted as it is written, without holding the text. */
    static long jsonBytes(Object value) {
        CountingStream counter = new CountingStream();
        try {
            JSON.writeValue(counter, value);
        } catch (Exception e) {
            // Arguments that cannot be written as JSON cannot be forwarded either; the count so far stands.
            log.debug("Could not measure MCP arguments: {}", e.toString());
        }
        return counter.count;
    }

    private void audit(McpRequest request, long size, long limit) {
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
            payload.put("policy_decision", "DENY");
            payload.put("error_code", CODE);
            payload.put("arguments_bytes", size);
            payload.put("max_arguments_bytes", limit);
            payload.put("trace_id", request.getTraceId());
            if (request.getSessionId() != null) {
                payload.put("session_id", request.getSessionId());
            }
            if (request.getUserId() != null) {
                payload.put("user_id", request.getUserId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), AUDIT_EVENT,
                    payload));
        } catch (Exception e) {
            log.warn("Failed to write the {} audit event: {}", AUDIT_EVENT, e.getMessage());
        }
    }

    /** The refused call's tool-call row, as the policy filter records a denied one. */
    private void record(McpRequest request, McpResponse refused) {
        if (toolCalls == null) {
            return;
        }
        try {
            toolCalls.save(McpAuditPreFilter.toolCallRecord(request, refused));
        } catch (Exception e) {
            log.warn("Failed to save the tool-call row of an MCP call refused as too large: {}", e.getMessage());
        }
    }

    private static final class CountingStream extends OutputStream {
        long count;

        @Override
        public void write(int b) {
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            count += len;
        }
    }
}
