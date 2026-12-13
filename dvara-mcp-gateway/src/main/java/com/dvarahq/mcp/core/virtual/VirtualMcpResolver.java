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
package com.dvarahq.mcp.core.virtual;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.VirtualMcpServer;
import com.dvarahq.gateway.core.mcp.VirtualMcpServerRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Composition engine for virtual MCP servers. Turns a virtual server (name + member servers +
 * tool allow-list) into a curated, namespaced tool surface, and validates a namespaced {@code tools/call}
 * against the allow-list + membership.
 *
 * <p>Tool names use the existing northbound scheme {@code {serverId}__{tool}}; the allow-list is
 * default-deny, so only explicitly allow-listed tools are exposed or callable. Everything here is a pure
 * lookup over the two workspace-scoped repositories — no upstream I/O, no framework coupling.
 */
public class VirtualMcpResolver {

    /** Must match {@code DvaraNativeMcpHandler.NAMESPACE_SEP}. */
    public static final String NAMESPACE_SEP = "__";

    private final McpServerRepository mcpServerRepository;
    private final VirtualMcpServerRepository virtualRepository;

    public VirtualMcpResolver(McpServerRepository mcpServerRepository,
                              VirtualMcpServerRepository virtualRepository) {
        this.mcpServerRepository = mcpServerRepository;
        this.virtualRepository = virtualRepository;
    }

    /** The active virtual server named {@code name} for this workspace, if any. */
    public Optional<VirtualMcpServer> resolve(String workspaceId, String name) {
        if (workspaceId == null || name == null || name.isBlank()) {
            return Optional.empty();
        }
        return virtualRepository.findByNameAndWorkspaceId(name, workspaceId)
                .filter(v -> v.getStatus() == null || v.getStatus() == McpServerStatus.ACTIVE);
    }

    /**
     * The curated, namespaced tools a virtual server exposes: the union of its member servers' catalogs
     * filtered to the allow-list. An unknown virtual server, an inactive one, or a member with no synced
     * catalog contributes nothing.
     */
    public List<CuratedTool> curatedTools(String workspaceId, String name) {
        VirtualMcpServer virtual = resolve(workspaceId, name).orElse(null);
        if (virtual == null) {
            return List.of();
        }
        Set<String> allow = virtual.getToolAllowList();
        if (allow == null || allow.isEmpty() || virtual.getMemberServerIds() == null) {
            return List.of();
        }
        List<CuratedTool> out = new ArrayList<>();
        for (String memberServerId : virtual.getMemberServerIds()) {
            McpServer member = mcpServerRepository.findByServerIdAndWorkspaceId(memberServerId, workspaceId).orElse(null);
            // Only an ACTIVE member contributes tools. A QUARANTINED member was listed with the
            // very parameter text that caused its quarantine, and a DISABLED or SUSPENDED one too.
            if (member == null || member.getToolCatalog() == null || !isActive(member)) {
                continue;
            }
            for (McpToolDefinition tool : member.getToolCatalog()) {
                String namespaced = memberServerId + NAMESPACE_SEP + tool.getName();
                if (allow.contains(namespaced)) {
                    out.add(new CuratedTool(memberServerId, tool, namespaced));
                }
            }
        }
        return out;
    }

    /**
     * Whether a namespaced {@code tools/call} is permitted through this virtual server: the tool must be
     * allow-listed <em>and</em> its owning server must be a declared member (so a stray allow-list entry
     * for a non-member server can never route). Default-deny.
     */
    public boolean isCallAllowed(String workspaceId, String name, String namespacedToolName) {
        VirtualMcpServer virtual = resolve(workspaceId, name).orElse(null);
        if (virtual == null || namespacedToolName == null) {
            return false;
        }
        Set<String> allow = virtual.getToolAllowList();
        if (allow == null || !allow.contains(namespacedToolName)) {
            return false;
        }
        int sep = namespacedToolName.indexOf(NAMESPACE_SEP);
        if (sep < 0) {
            return false;
        }
        String serverId = namespacedToolName.substring(0, sep);
        return virtual.getMemberServerIds() != null && virtual.getMemberServerIds().contains(serverId);
    }

    /** A server with no status is treated as ACTIVE, the same as a virtual server with none. */
    public static boolean isActive(McpServer server) {
        return server.getStatus() == null || server.getStatus() == McpServerStatus.ACTIVE;
    }

    /** A tool exposed by a virtual server: the owning member's {@code serverId}, the tool, and its
     *  {@code {serverId}__{tool}} namespaced name. */
    public record CuratedTool(String serverId, McpToolDefinition tool, String namespacedName) {
    }
}
