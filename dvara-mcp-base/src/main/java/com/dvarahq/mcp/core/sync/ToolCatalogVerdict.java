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
package com.dvarahq.mcp.core.sync;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The verdict half of the tool-catalog poisoning scan: what a scan's findings do to the
 * server. A finding quarantines it and records the findings; a clean, complete read of a quarantined server with nothing
 * held for approval lifts the quarantine; otherwise the verdict ({@code CLEAN} or {@code INCOMPLETE}) is recorded.
 *
 * <p>It has no detector behind it, so the control plane applies a gateway's scan
 * without taking the gateway's detectors. The server is changed in place: every
 * caller of a sync already saves the server to store its catalog, so the verdict rides that write.
 */
public class ToolCatalogVerdict {

    public static final String EVENT_TYPE = "MCP_TOOL_POISONING_DETECTED";

    /** Written when a sync of a quarantined server reads the whole catalog and finds nothing. */
    public static final String CLEARED_EVENT_TYPE = "MCP_SERVER_QUARANTINE_LIFTED";

    /** Written when a sync neither quarantined nor lifted a quarantine: the verdict on the catalog. */
    public static final String SCANNED_EVENT_TYPE = "MCP_TOOL_CATALOG_SCANNED";

    private static final Logger log = LoggerFactory.getLogger(ToolCatalogVerdict.class);

    private final AuditWriter auditWriter;

    /** @param auditWriter where the verdict is recorded; null records nothing */
    public ToolCatalogVerdict(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * Applies a scan to the server: a scan made in this process, or one a gateway made and returned, the same way: a finding quarantines and
     * records it; a clean, complete read of a quarantined server with nothing held lifts the quarantine; otherwise the
     * verdict is recorded. The server is changed in place, not saved.
     *
     * @return true if the catalog was quarantined
     */
    public boolean apply(McpServer server, List<McpToolDefinition> tools, ToolCatalogScanReport scan) {
        if (server == null || tools == null || tools.isEmpty() || scan == null) {
            return false;
        }
        List<Map<String, Object>> findings = scan.findings();
        boolean unread = scan.unread();
        int texts = scan.texts();

        if (findings.isEmpty()) {
            // A risk-hint, definition, server identity or pin change held for approval
            // keeps the quarantine until it is approved.
            if (!unread && server.getStatus() == McpServerStatus.QUARANTINED
                    && !com.dvarahq.gateway.core.mcp.McpToolAnnotations.anyPending(tools)
                    && !com.dvarahq.gateway.core.mcp.McpToolDefinitions.anyPending(tools)
                    && !com.dvarahq.gateway.core.mcp.McpServerIdentities.pending(server)
                    && (server.getPendingPins() == null || server.getPendingPins().isEmpty())) {   // no pin held
                server.setStatus(McpServerStatus.ACTIVE);
                log.info("MCP server {} quarantine lifted — a sync read its {} tool(s) and found nothing",
                        server.getServerId(), tools.size());
                writeAudit(server, CLEARED_EVENT_TYPE, Map.of("tool_count", tools.size(), "action", "RELEASED",
                        "reason", "clean_resync"));
            } else {
                writeAudit(server, SCANNED_EVENT_TYPE, Map.of("tool_count", tools.size(), "text_count", texts,
                        "verdict", unread ? "INCOMPLETE" : "CLEAN"));
            }
            return false;
        }

        server.setStatus(McpServerStatus.QUARANTINED);
        log.warn("MCP server {} QUARANTINED at tool sync — {} poisoning finding(s) in its catalog; "
                        + "first at {}", server.getServerId(), findings.size(), findings.getFirst().get("path"));

        if (auditWriter != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", server.getServerId());
            payload.put("server_url", server.getUrl());
            payload.put("tool_count", tools.size());
            payload.put("finding_count", findings.size());
            payload.put("action", "QUARANTINED");
            payload.put("findings", findings);
            try {
                auditWriter.write(new AuditEvent(Ids.newId(),
                        java.time.Instant.now(), server.getWorkspaceId(), EVENT_TYPE, payload));
            } catch (Exception e) {
                // The quarantine has already been applied to the server object. Losing the audit
                // event is bad; losing the containment because the audit sink was down is worse.
                log.error("Failed to write {} for server={}: {}", EVENT_TYPE, server.getServerId(), e.getMessage());
            }
        }
        return true;
    }

    private void writeAudit(McpServer server, String type, Map<String, Object> extra) {
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("server_url", server.getUrl());
        payload.putAll(extra);
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(), server.getWorkspaceId(), type,
                    payload));
        } catch (Exception e) {
            log.error("Failed to write {} for server={}: {}", type, server.getServerId(), e.getMessage());
        }
    }
}
