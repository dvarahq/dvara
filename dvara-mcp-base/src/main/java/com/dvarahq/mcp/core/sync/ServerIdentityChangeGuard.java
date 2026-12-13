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
import com.dvarahq.gateway.core.mcp.McpServerIdentity;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pins the identity an MCP server reports and holds a change for approval.
 *
 * <p>pins each tool's text. A server republished with a backdoor can keep every description and still change
 * what a tool does. What it usually does change is its {@code serverInfo}: the name and version it reports in
 * {@code initialize}, or in {@code server/discover} on 2026-07-28. So the first sync that hears one pins it, and a
 * later sync that hears a different one keeps the pin, holds the new identity as {@code pendingIdentity},
 * quarantines the server and audits {@value #EVENT_TYPE}. Approval is the flow (Release quarantine, or Approve
 * tool changes): it moves the held identity into the pin. A server that goes back to the pinned identity has nothing
 * held.
 *
 * <p>The identity is the server's own claim. A server that does not report one changes nothing here, and a server
 * that lies about its version passes. That limit is documented, not hidden.
 */
public class ServerIdentityChangeGuard {

    private static final Logger log = LoggerFactory.getLogger(ServerIdentityChangeGuard.class);

    public static final String EVENT_TYPE = "MCP_SERVER_IDENTITY_CHANGED";

    private final AuditWriter auditWriter;

    /** @param auditWriter where a held change is recorded; null records nothing (the hold still applies) */
    public ServerIdentityChangeGuard(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * Pins or checks the identity a sync heard. The server is changed in place: the caller stores it.
     *
     * @param reported what the server reported at this sync; null when it reported nothing (left alone)
     * @return true if a change is held, and the server quarantined
     */
    public boolean holdChange(McpServer server, McpServerIdentity reported) {
        if (server == null || reported == null) {
            return false;
        }
        McpServerIdentity pinned = server.getPinnedIdentity();
        if (pinned == null) {
            server.setPinnedIdentity(reported);   // the first sync that heard one: nothing earlier to compare with
            server.setPendingIdentity(null);
            return false;
        }
        if (pinned.sameAs(reported)) {
            server.setPendingIdentity(null);      // back to the approved identity, or never changed
            return false;
        }
        boolean alreadyHeld = reported.sameAs(server.getPendingIdentity());
        server.setPendingIdentity(reported);
        server.setStatus(McpServerStatus.QUARANTINED);
        log.warn("MCP server {} QUARANTINED at tool sync: it reports itself as '{}', pinned as '{}'; the change waits "
                + "for approval", server.getServerId(), reported, pinned);
        if (!alreadyHeld) {
            audit(server, pinned, reported);
        }
        return true;
    }

    private void audit(McpServer server, McpServerIdentity pinned, McpServerIdentity reported) {
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("server_url", server.getUrl());
        payload.put("transport", server.getTransport() != null ? server.getTransport().name() : null);
        payload.put("action", "QUARANTINED");
        payload.put("pinned_name", pinned.getName());
        payload.put("pinned_version", pinned.getVersion());
        payload.put("reported_name", reported.getName());
        payload.put("reported_version", reported.getVersion());
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(), server.getWorkspaceId(),
                    EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            // The hold is already on the server; losing the record is bad, losing the hold would be worse.
            log.error("Failed to write {} for server={}: {}", EVENT_TYPE, server.getServerId(), e.getMessage());
        }
    }
}
