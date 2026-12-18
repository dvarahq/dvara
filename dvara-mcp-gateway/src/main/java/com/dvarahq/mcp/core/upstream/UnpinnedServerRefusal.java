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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.mcp.core.sync.McpUnpinnedServerSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Refuses an MCP server that is not pinned, where its workspace asks for that ({@link McpUnpinnedServerSettings}).
 *
 * <p>The gateway asks before it reaches a server: the routing step for every call, the tool sync before it reads, and
 * the connector before it starts a process or opens a connection, so a health probe or a tool list is refused too. A
 * refused server is not started and not connected to. The refusal is 403 {@value #CODE}, recorded as a DENY.</p>
 *
 * <p>Pinned means: a STDIO server holds a pin taken for its current command and arguments; a Streamable HTTP or SSE
 * server holds a TLS key pin. A REST or REST bridge server cannot carry a pin, so a workspace that refuses unpinned
 * servers refuses it. A pin that no longer matches is not this class's business: the pin check refuses and
 * quarantines that server.</p>
 */
public final class UnpinnedServerRefusal {

    private static final Logger log = LoggerFactory.getLogger(UnpinnedServerRefusal.class);

    /** The code a refused call is answered with. */
    public static final String CODE = "mcp_server_unpinned";

    /** The code a refused tool sync fails with. */
    public static final String SYNC_CODE = "MCP_SERVER_UNPINNED";

    private final WorkspaceRepository workspaces;

    /** @param workspaces where a workspace's setting is read; null refuses nothing */
    public UnpinnedServerRefusal(WorkspaceRepository workspaces) {
        this.workspaces = workspaces;
    }

    /**
     * Why the server is refused, or null when it may run: its workspace does not refuse unpinned servers, or the
     * server is pinned. A workspace whose settings cannot be read refuses an unpinned server.
     */
    public String refuses(McpServer server) {
        if (server == null) {
            return null;
        }
        String unpinned = unpinnedReason(server);
        if (unpinned == null || !enabled(server)) {
            return null;
        }
        return unpinned;
    }

    /** Why the server is not pinned, or null when it is. The rule is {@link UnpinnedServers#reason}. */
    public static String unpinnedReason(McpServer server) {
        return UnpinnedServers.reason(server);
    }

    /** The sentence a refusal carries. */
    public static String message(String serverId, String reason) {
        return "MCP server '" + serverId + "' was not called: its workspace refuses servers that are not pinned ("
                + McpUnpinnedServerSettings.KEY + "), and this one is not (" + reason + "). Nothing was started or "
                + "connected to. Pin the server, or turn the setting off.";
    }

    /** The answer to a call refused here. Nothing was started. */
    public static McpResponse response(McpServer server, String reason) {
        String message = message(server != null ? server.getServerId() : null, reason);
        return McpResponse.builder()
                .httpStatus(403)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", CODE)))
                .latencyMs(0)
                .responseBytes(0)
                .errorCode(CODE)
                .errorMessage(message)
                .build();
    }

    private boolean enabled(McpServer server) {
        if (workspaces == null || server.getWorkspaceId() == null) {
            return false;
        }
        try {
            return McpUnpinnedServerSettings.enabled(workspaces.findById(server.getWorkspaceId())
                    .map(Workspace::governanceSettings).orElse(null));
        } catch (RuntimeException e) {
            log.warn("Could not read {} of workspace {}; unpinned server {} is refused: {}",
                    McpUnpinnedServerSettings.KEY, server.getWorkspaceId(), server.getServerId(), e.toString());
            return true;
        }
    }

    /** Thrown where a process would start or a connection would open; nothing was started. */
    public static final class Refused extends IllegalStateException {

        private final String serverId;
        private final String reason;

        public Refused(McpServer server, String reason) {
            super(message(server.getServerId(), reason));
            this.serverId = server.getServerId();
            this.reason = reason;
        }

        public String serverId() {
            return serverId;
        }

        public String reason() {
            return reason;
        }

        /** The refusal behind a failure, or null. */
        public static Refused find(Throwable failure) {
            int depth = 0;
            for (Throwable t = failure; t != null && depth < 16; t = t.getCause(), depth++) {
                if (t instanceof Refused refused) {
                    return refused;
                }
            }
            return null;
        }
    }
}
