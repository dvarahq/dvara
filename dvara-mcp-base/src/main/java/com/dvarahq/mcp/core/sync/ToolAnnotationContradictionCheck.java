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
import com.dvarahq.gateway.core.mcp.McpToolAnnotationContradictions;
import com.dvarahq.gateway.core.mcp.McpToolAnnotationContradictions.Contradiction;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Flags, at each sync, the tool risk hints that contradict what a tool plainly does.
 *
 * <p>{@link McpToolAnnotationContradictions} holds the rules. This step runs them on the fresh catalog and audits
 * {@value #EVENT_TYPE} for each contradiction the stored catalog did not already have, so a re-sync of an unchanged
 * catalog writes nothing. Nothing is stored: the control plane runs the same rules on the stored catalog to show the flags,
 * so a flag cannot outlive the hint it is about.
 *
 * <p>A flag changes nothing else. The hint stays in force, the server is not quarantined, and no policy decision
 * reads the flag. It is there so a person reviews the hint before trusting it.
 */
public class ToolAnnotationContradictionCheck {

    private static final Logger log = LoggerFactory.getLogger(ToolAnnotationContradictionCheck.class);

    public static final String EVENT_TYPE = "MCP_TOOL_ANNOTATION_CONTRADICTION";

    private final AuditWriter auditWriter;

    /** @param auditWriter where a new flag is recorded; null records nothing */
    public ToolAnnotationContradictionCheck(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * Checks a freshly synced catalog against the rules, and audits the contradictions the server's stored catalog
     * did not have. Call it after the annotation guard, so a held hint is checked as pending.
     *
     * @return the contradictions not seen before
     */
    public List<Contradiction> check(McpServer server, List<McpToolDefinition> fresh) {
        List<Contradiction> now = McpToolAnnotationContradictions.check(fresh);
        if (server == null || now.isEmpty()) {
            return List.of();
        }
        Set<Contradiction> before = new HashSet<>(McpToolAnnotationContradictions.check(server.getToolCatalog()));
        List<Contradiction> added = new ArrayList<>();
        for (Contradiction c : now) {
            if (!before.contains(c)) {
                added.add(c);
            }
        }
        if (added.isEmpty()) {
            return added;
        }
        log.warn("MCP server {}: {} tool risk hint(s) contradict what the tool does: {}", server.getServerId(),
                added.size(), added.stream().map(c -> c.tool() + "/" + c.hint()).toList());
        audit(server, added);
        return added;
    }

    private void audit(McpServer server, List<Contradiction> added) {
        if (auditWriter == null) {
            return;
        }
        List<Map<String, Object>> flags = new ArrayList<>();
        for (Contradiction c : added) {
            Map<String, Object> flag = new LinkedHashMap<>();
            flag.put("tool_name", c.tool());
            flag.put("hint", c.hint());
            flag.put("claimed", c.claimed());
            flag.put("rule", c.rule());
            flag.put("reason", c.reason());
            flag.put("pending", c.pending());
            flags.add(flag);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("server_url", server.getUrl());
        payload.put("contradictions", flags);
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(), server.getWorkspaceId(),
                    EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            // The flag still shows in the control plane, which reruns the rules on the stored catalog.
            log.error("Failed to write {} for server={}: {}", EVENT_TYPE, server.getServerId(), e.getMessage());
        }
    }
}
