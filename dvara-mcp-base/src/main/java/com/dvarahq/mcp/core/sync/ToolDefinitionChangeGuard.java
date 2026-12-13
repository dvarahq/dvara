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
import com.dvarahq.gateway.core.mcp.McpToolDefinitions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pins each tool's definition and holds a change to it for approval: the rug-pull.
 *
 * <p>A tool's description and schemas are what a model reads to decide whether and how to call it. A server can
 * behave while it is being approved and rewrite them afterwards. The poisoning scan reads the new text, but a rewrite
 * that carries no instruction it knows still changes what agents are told. So every sync pins
 * {@link McpToolDefinitions#hash} on each tool, and a re-sync whose hash differs from the pinned one does not take
 * effect: the approved definition stays in force, the new one is kept as {@code pendingDefinition}, the server is
 * quarantined, and {@value #EVENT_TYPE} is audited with each tool's changed parts and both hashes. Approval (Release
 * quarantine, or Approve tool changes) moves the pending definition into force and pins its hash.
 *
 * <p>The gateway serves the stored catalog, never the server's live list, so a change reaches agents only through a
 * sync; this is where it is caught. A tool new to the catalog, and a first sync, are left to the catalog scans. A server that goes back to the approved definition has nothing pending.
 */
public class ToolDefinitionChangeGuard {

    private static final Logger log = LoggerFactory.getLogger(ToolDefinitionChangeGuard.class);

    public static final String EVENT_TYPE = "MCP_TOOL_DEFINITION_CHANGED";

    /** A changed description is evidence the operator needs, but the server chooses its length. */
    private static final int MAX_EXCERPT = 200;

    private final AuditWriter auditWriter;

    /** @param auditWriter where a held change is recorded; null records nothing (the hold still applies) */
    public ToolDefinitionChangeGuard(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * Pins every tool in a freshly synced catalog and holds every changed definition. The fresh catalog is changed in
     * place: the caller stores it with the server.
     *
     * @return true if a change is held, and the server quarantined
     */
    public boolean holdChanges(McpServer server, List<McpToolDefinition> fresh) {
        if (server == null || fresh == null) {
            return false;
        }
        Map<String, McpToolDefinition> stored = new LinkedHashMap<>();
        if (server.getToolCatalog() != null) {
            for (McpToolDefinition tool : server.getToolCatalog()) {
                if (tool.getName() != null) {
                    stored.put(tool.getName(), tool);
                }
            }
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        boolean newChange = false;
        for (McpToolDefinition tool : fresh) {
            String claimedHash = McpToolDefinitions.hash(tool);
            McpToolDefinition before = tool.getName() != null ? stored.get(tool.getName()) : null;
            if (before == null || McpToolDefinitions.pinned(before).equals(claimedHash)) {
                tool.setDefinitionHash(claimedHash);   // pinned: new to the catalog, or unchanged
                continue;
            }
            List<String> changed = McpToolDefinitions.changed(before, tool);
            McpToolDefinition.PendingDefinition pending = McpToolDefinition.PendingDefinition.builder()
                    .description(tool.getDescription())
                    .inputSchema(tool.getInputSchema())
                    .outputSchema(tool.getOutputSchema())
                    .ui(tool.getUi())
                    .uiResourceHash(tool.getUiResourceHash())
                    .definitionHash(claimedHash)
                    .build();
            String approvedHash = McpToolDefinitions.pinned(before);
            tool.setDescription(before.getDescription());
            tool.setInputSchema(before.getInputSchema());
            tool.setOutputSchema(before.getOutputSchema());
            // The approved MCP Apps metadata and template stay in force too; the gateway serves only that one.
            tool.setUi(before.getUi());
            tool.setUiResourceHash(before.getUiResourceHash());
            tool.setDefinitionHash(approvedHash);
            tool.setPendingDefinition(pending);
            boolean alreadyHeld = before.getPendingDefinition() != null
                    && Objects.equals(before.getPendingDefinition().getDefinitionHash(), claimedHash);
            newChange |= !alreadyHeld;
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("tool_name", tool.getName());
            change.put("changed_fields", changed);
            change.put("approved_hash", approvedHash);
            change.put("claimed_hash", claimedHash);
            if (changed.contains(McpToolDefinitions.DESCRIPTION)) {
                change.put("approved_description", excerpt(before.getDescription()));
                change.put("claimed_description", excerpt(pending.getDescription()));
            }
            changes.add(change);
        }
        if (changes.isEmpty()) {
            return false;
        }
        server.setStatus(McpServerStatus.QUARANTINED);
        log.warn("MCP server {} QUARANTINED at tool sync: {} tool(s) changed their definition; the change waits for "
                + "approval", server.getServerId(), changes.size());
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

    private static String excerpt(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_EXCERPT ? s : s.substring(0, MAX_EXCERPT) + "…";
    }
}
