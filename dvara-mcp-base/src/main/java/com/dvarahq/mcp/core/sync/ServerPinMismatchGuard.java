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
import com.dvarahq.gateway.core.mcp.McpServerQuarantine;
import com.dvarahq.mcp.core.upstream.McpServerNotPinned;
import com.dvarahq.mcp.core.upstream.McpServerPinMismatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records a server that is not what it is pinned to, and holds the change for approval.
 *
 * <p>Both planes find a mismatch: the control plane when a tool sync starts the server or connects to it, a gateway when a
 * call does. The control plane holds what it found as the server's pending pins, quarantines it and records
 * {@value #EVENT_TYPE} with {@code action=QUARANTINED} ({@link #hold}). A gateway has no database: it refuses the call
 * and records the event with {@code action=REFUSED} ({@link #refused}); the control plane reads that event as it lands and
 * holds the change the same way. Approval is the flow.
 *
 * <p>: the guard uses only the open pin rules. Holding and quarantining come through {@link McpServerQuarantine};
 * with its default, {@link McpServerQuarantine#NONE}, {@link #hold} quarantines nothing and records the mismatch as
 * {@code action=REFUSED}: the call is refused and the operator re-pins the server in {@code gateway.yaml}.
 */
public class ServerPinMismatchGuard {

    private static final Logger log = LoggerFactory.getLogger(ServerPinMismatchGuard.class);

    public static final String EVENT_TYPE = "MCP_SERVER_PIN_MISMATCH";

    /**
     * A gateway refused to start a STDIO server whose script or executable has no pin yet. Not a mismatch, so
     * The control plane quarantines nothing when it lands; the first gateway sync takes the pin.
     */
    public static final String NOT_PINNED_EVENT_TYPE = "MCP_SERVER_NOT_PINNED";

    private final AuditWriter auditWriter;

    private final McpServerQuarantine quarantine;

    /** What this pod last recorded per server, so a refused call repeated every second is recorded once. */
    private final Map<String, String> recorded = new ConcurrentHashMap<>();

    /** @param auditWriter where a mismatch is recorded; null records nothing (the refusal and the hold still apply) */
    public ServerPinMismatchGuard(AuditWriter auditWriter) {
        this(auditWriter, McpServerQuarantine.NONE);
    }

    /**
     * @param auditWriter where a mismatch is recorded; null records nothing
     * @param quarantine what {@link #hold} does beyond refusing; null is {@link McpServerQuarantine#NONE}
     */
    public ServerPinMismatchGuard(AuditWriter auditWriter, McpServerQuarantine quarantine) {
        this.auditWriter = auditWriter;
        this.quarantine = quarantine != null ? quarantine : McpServerQuarantine.NONE;
    }

    /**
     * The control plane: holds what was found, quarantines the server and records it. The server is changed in place: the
     * caller stores it. With no quarantine ({@link McpServerQuarantine#NONE}) the server is left as it is and the
     * mismatch is recorded as refused, once per server and finding.
     *
     * @return true when this is a new hold; false when nothing is held
     */
    public boolean hold(McpServer server, McpServerPinMismatch mismatch) {
        if (!quarantine.quarantines()) {
            refused(server, mismatch);
            return false;
        }
        boolean fresh = quarantine.hold(server, mismatch.found());
        log.warn("MCP server {} QUARANTINED: it is not what it is pinned to (pin={} pinned={} found={}); the change "
                + "waits for approval", server.getServerId(), mismatch.pin(), mismatch.pinned(), mismatch.foundText());
        if (fresh) {
            write(server, mismatch, "QUARANTINED");
        }
        return fresh;
    }

    /** A gateway: records a refused call, once per server and finding. */
    public void refused(McpServer server, McpServerPinMismatch mismatch) {
        String key = server.getWorkspaceId() + "/" + server.getServerId();
        String finding = mismatch.pin() + " " + mismatch.pinned() + " " + mismatch.foundText();
        if (finding.equals(recorded.put(key, finding))) {
            return;
        }
        write(server, mismatch, "REFUSED");
    }

    /**
     * — a gateway: records a start refused because the server's script or executable has no pin yet, once per
     * server, command and reason. Recorded as {@value #NOT_PINNED_EVENT_TYPE} with {@code action=REFUSED}.
     */
    public void refusedNotPinned(McpServer server, McpServerNotPinned refusal) {
        String key = "unpinned " + server.getWorkspaceId() + "/" + server.getServerId();
        String finding = server.getCommand() + " " + server.getArgs() + " " + refusal.reason();
        if (finding.equals(recorded.put(key, finding)) || auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("transport", server.getTransport() != null ? server.getTransport().name() : null);
        payload.put("action", "REFUSED");
        payload.put("pin", "stdio");
        payload.put("command", server.getCommand());
        payload.put("args", server.getArgs());
        payload.put("reason", refusal.reason());
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(), server.getWorkspaceId(),
                    NOT_PINNED_EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            log.error("Failed to write {} for server={}: {}", NOT_PINNED_EVENT_TYPE, server.getServerId(),
                    e.getMessage());
        }
    }

    private void write(McpServer server, McpServerPinMismatch mismatch, String action) {
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("server_url", server.getUrl());
        payload.put("transport", server.getTransport() != null ? server.getTransport().name() : null);
        payload.put("action", action);
        payload.put("pin", mismatch.pin());
        payload.put("pinned", mismatch.pinned());
        payload.put("found", mismatch.foundText());
        var found = mismatch.found();
        if (found.getTlsKeySha256() != null) {
            payload.put("found_tls_key_sha256", found.getTlsKeySha256());
        }
        if (found.getStdio() != null) {
            Map<String, Object> stdio = new LinkedHashMap<>();
            stdio.put("kind", found.getStdio().getKind().name());
            stdio.put("subject", found.getStdio().getSubject());
            stdio.put("sha256", found.getStdio().getSha256());
            stdio.put("command", found.getStdio().getCommand());
            stdio.put("args", found.getStdio().getArgs());
            payload.put("found_stdio", stdio);
        }
        if (found.getStdioUnpinned() != null) {
            payload.put("found_unreadable", found.getStdioUnpinned());
        }
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(), server.getWorkspaceId(),
                    EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            log.error("Failed to write {} for server={}: {}", EVENT_TYPE, server.getServerId(), e.getMessage());
        }
    }
}
