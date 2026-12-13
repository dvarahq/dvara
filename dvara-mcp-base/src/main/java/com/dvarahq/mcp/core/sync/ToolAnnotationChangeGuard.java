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
import com.dvarahq.gateway.core.mcp.McpToolAnnotations;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Holds a change to a tool's risk hints for an operator's approval.
 *
 * <p>A tool's annotations are the server's claims about it. A server that flips {@code destructiveHint} from true to
 * false, or starts claiming {@code readOnlyHint}, has changed a security claim, and a policy or an approval rule may
 * rest on it. So a re-sync that changes any of the four hints of a tool already in the catalog does not take effect:
 * the approved annotations stay in force, the new ones are kept as {@code pendingAnnotations}, the server is
 * quarantined, and {@value #EVENT_TYPE} is audited with each tool's before and after. Releasing the quarantine in
 * The control plane is the approval: it moves the pending annotations into force. A server that goes back to the approved
 * claims has nothing pending.
 *
 * <p>A tool new to the catalog is not a change to a claim, and is left to the catalog scans. The comparison is on the
 * value in force of each hint, so a hint added with its default value changes nothing.
 */
public class ToolAnnotationChangeGuard {

    private static final Logger log = LoggerFactory.getLogger(ToolAnnotationChangeGuard.class);

    public static final String EVENT_TYPE = "MCP_TOOL_ANNOTATIONS_CHANGED";

    private final AuditWriter auditWriter;

    /** @param auditWriter where a held change is recorded; null records nothing (the hold still applies) */
    public ToolAnnotationChangeGuard(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * Compares a freshly synced catalog with the server's stored one and holds every changed claim. The fresh
     * catalog is changed in place, as the poisoning scan changes the server: the caller stores both together.
     *
     * @return true if a change is held, and the server quarantined
     */
    public boolean holdChanges(McpServer server, List<McpToolDefinition> fresh) {
        if (server == null || fresh == null || server.getToolCatalog() == null || server.getToolCatalog().isEmpty()) {
            return false;
        }
        Map<String, McpToolDefinition> stored = new LinkedHashMap<>();
        for (McpToolDefinition tool : server.getToolCatalog()) {
            if (tool.getName() != null) {
                stored.put(tool.getName(), tool);
            }
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        boolean newChange = false;
        for (McpToolDefinition tool : fresh) {
            McpToolDefinition before = tool.getName() != null ? stored.get(tool.getName()) : null;
            if (before == null) {
                continue;
            }
            Map<String, Object> approved = before.getAnnotations();
            Map<String, Object> claimed = tool.getAnnotations() != null ? tool.getAnnotations() : Map.of();
            List<String> changed = McpToolAnnotations.changed(approved, claimed);
            if (changed.isEmpty()) {
                continue;
            }
            tool.setAnnotations(approved);
            tool.setPendingAnnotations(claimed);
            boolean alreadyHeld = Objects.equals(McpToolAnnotations.declared(before.getPendingAnnotations()),
                    McpToolAnnotations.declared(claimed)) && before.getPendingAnnotations() != null;
            newChange |= !alreadyHeld;
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("tool_name", tool.getName());
            change.put("changed_hints", changed);
            change.put("approved", McpToolAnnotations.declared(approved));
            change.put("claimed", McpToolAnnotations.declared(claimed));
            changes.add(change);
        }
        if (changes.isEmpty()) {
            return false;
        }
        server.setStatus(McpServerStatus.QUARANTINED);
        log.warn("MCP server {} QUARANTINED at tool sync: {} tool(s) changed a risk hint; the change waits for an "
                + "operator to release the quarantine", server.getServerId(), changes.size());
        if (newChange) {
            audit(server, changes);
        }
        return true;
    }

    private void audit(McpServer server, List<Map<String, Object>> changes) {
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("server_url", server.getUrl());
        payload.put("action", "QUARANTINED");
        payload.put("changes", changes);
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(), server.getWorkspaceId(),
                    EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            // The hold is already on the server; losing the record is bad, losing the hold would be worse.
            log.error("Failed to write {} for server={}: {}", EVENT_TYPE, server.getServerId(), e.getMessage());
        }
    }
}
