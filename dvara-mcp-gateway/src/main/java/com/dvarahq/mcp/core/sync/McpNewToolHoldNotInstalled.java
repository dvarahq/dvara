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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpNewToolHold;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The tool sync's step when no new-tool hold is installed. It never holds a tool, and never lets one through that a
 * workspace wanted reviewed.
 *
 * <p>Where the server's workspace turns the hold on ({@value McpNewToolHoldSettings#KEY}) and a later sync finds a tool
 * the stored catalog does not list, the sync fails with {@code MCP_TOOL_SYNC_FAILED}. A failed sync stores nothing, so
 * the server keeps the catalog it had and the new tool is not usable. A first sync, a sync with no new tool, and a
 * workspace with the hold off pass unchanged. A workspace whose settings cannot be read is treated as holding.
 */
public class McpNewToolHoldNotInstalled implements McpNewToolHold {

    private static final Logger log = LoggerFactory.getLogger(McpNewToolHoldNotInstalled.class);

    /** What the sync's error says, after the server and the tools. */
    static final String REASON = "its workspace holds new tools for approval, but this gateway has no new-tool hold "
            + "installed. Nothing was stored: the server keeps the tools it had";

    private final WorkspaceRepository workspaces;

    /** @param workspaces where the workspace's setting is read; null reads every workspace as off */
    public McpNewToolHoldNotInstalled(WorkspaceRepository workspaces) {
        this.workspaces = workspaces;
    }

    @Override
    public List<String> holdNewTools(McpServer server, List<McpToolDefinition> fresh) {
        if (server == null || fresh == null || server.getLastToolSync() == null || !enabled(server)) {
            return List.of();
        }
        Set<String> stored = new HashSet<>();
        if (server.getToolCatalog() != null) {
            for (McpToolDefinition tool : server.getToolCatalog()) {
                if (tool != null && tool.getName() != null) {
                    stored.add(tool.getName());
                }
            }
        }
        List<String> added = new ArrayList<>();
        for (McpToolDefinition tool : fresh) {
            if (tool != null && tool.getName() != null && !stored.contains(tool.getName())) {
                added.add(tool.getName());
            }
        }
        if (added.isEmpty()) {
            return List.of();
        }
        log.warn("MCP tool sync refused: server={} lists new tool(s) {} and its workspace {} holds new tools, but no "
                + "new-tool hold is installed", server.getServerId(), added, server.getWorkspaceId());
        throw new GatewayException("MCP_TOOL_SYNC_FAILED", "MCP server '" + server.getServerId() + "' lists "
                + added.size() + " new tool(s) " + added + ", and " + REASON + ".");
    }

    private boolean enabled(McpServer server) {
        if (workspaces == null || server.getWorkspaceId() == null) {
            return false;
        }
        try {
            return McpNewToolHoldSettings.enabled(workspaces.findById(server.getWorkspaceId())
                    .map(Workspace::governanceSettings).orElse(null));
        } catch (RuntimeException e) {
            log.warn("Could not read {} of workspace {}; a new tool on server {} is refused: {}",
                    McpNewToolHoldSettings.KEY, server.getWorkspaceId(), server.getServerId(), e.toString());
            return true;
        }
    }
}
