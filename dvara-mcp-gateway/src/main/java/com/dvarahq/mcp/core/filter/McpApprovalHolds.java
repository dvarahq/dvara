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

import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpApprovalRules;
import com.dvarahq.gateway.core.mcp.McpDestructiveCalls;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.workspace.settings.GovernanceRule;
import com.dvarahq.gateway.core.workspace.settings.GovernanceRuleRepository;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which rules would hold an MCP call for a person, read the way the approval step reads them, for a gateway
 * that has no approval step: there, a call these rules hold is refused, never run.
 *
 * <ul>
 *   <li>The workspace's approval rules: tool globs and server ids, the typed rules first, else the workspace's
 *       settings ({@link McpApprovalRules}).</li>
 *   <li>The "every destructive operation waits for a person" switch ({@link McpDestructiveCalls}).</li>
 *   <li>The session risk hold the risk filter set ({@link McpRequest#getSessionRiskHold()}).</li>
 *   <li>The provenance hold, {@code mcp.provenance.mode} {@code approve} ({@link McpRequest#getProvenanceHold()}).</li>
 *   <li>The policy hold, a {@code REQUIRE_APPROVAL} rule that matched ({@link McpRequest#getPolicyHold()}).</li>
 * </ul>
 *
 * <p>With approvals switched off ({@code dvara.mcp-gateway.agentic.enabled} or {@code .approval.enabled} false) only
 * the provenance and policy holds count, as with the approval step: the rules hold nothing then, and those holds are
 * refused because nobody could approve them.
 */
public class McpApprovalHolds {

    private final WorkspaceRepository workspaces;
    private final GovernanceRuleRepository rules;
    private final boolean approvalsOn;

    /**
     * @param workspaces  the workspaces, or null when there are none to read
     * @param rules       the typed rules, or null to read the workspace's settings only
     * @param approvalsOn whether approvals are switched on
     */
    public McpApprovalHolds(WorkspaceRepository workspaces, GovernanceRuleRepository rules, boolean approvalsOn) {
        this.workspaces = workspaces;
        this.rules = rules;
        this.approvalsOn = approvalsOn;
    }

    /** The rules that hold this call; empty when none does. Throws when the workspace cannot be read. */
    public Set<String> of(McpRequest request) {
        Set<String> holds = new LinkedHashSet<>();
        if (approvalsOn) {
            String serverId = request.getServerId() != null ? request.getServerId()
                    : request.getResolvedServer() != null ? request.getResolvedServer().getServerId() : null;
            holds.addAll(byRules(request.getWorkspaceId(), request.getToolName(), request.getServerId()));
            if (request.getSessionRiskHold() != null) {
                holds.add(request.getSessionRiskHold());
            }
            if ("tools/call".equals(request.getOperation())) {
                String destructive = destructive(request.getWorkspaceId(), request.getResolvedServer(), serverId,
                        request.getToolName());
                if (destructive != null) {
                    holds.add(destructive);
                }
            }
        }
        if (request.getProvenanceHold() != null) {
            holds.add(request.getProvenanceHold());
        }
        if (request.getPolicyHold() != null) {
            holds.add(request.getPolicyHold());
        }
        return holds;
    }

    /**
     * The rules that hold a call of this tool now, as a task's later calls are checked: the approval rules and the
     * destructive switch. {@code server} is the tool's server with its synced catalog, or null.
     */
    public Set<String> ofTool(String workspaceId, String serverId, McpServer server, String toolName) {
        Set<String> holds = new LinkedHashSet<>();
        if (!approvalsOn) {
            return holds;
        }
        holds.addAll(byRules(workspaceId, toolName, serverId));
        String destructive = destructive(workspaceId, server, serverId, toolName);
        if (destructive != null) {
            holds.add(destructive);
        }
        return holds;
    }

    private Set<String> byRules(String workspaceId, String toolName, String serverId) {
        if (workspaceId == null) {
            return Set.of();
        }
        if (rules != null) {
            List<String> tools = rules.valuesOf(workspaceId, GovernanceRule.Kind.APPROVAL_TOOL);
            List<String> servers = rules.valuesOf(workspaceId, GovernanceRule.Kind.APPROVAL_SERVER);
            if (!tools.isEmpty() || !servers.isEmpty()) {
                return McpApprovalRules.matched(toolName, serverId, tools, servers);
            }
        }
        return McpApprovalRules.matched(toolName, serverId, settings(workspaceId));
    }

    private String destructive(String workspaceId, McpServer server, String serverId, String toolName) {
        if (workspaceId == null || toolName == null) {
            return null;
        }
        Map<String, Object> settings = settings(workspaceId);
        return settings == null ? null : McpDestructiveCalls.hold(settings, server, serverId, toolName);
    }

    private Map<String, Object> settings(String workspaceId) {
        if (workspaces == null) {
            return null;
        }
        return workspaces.findById(workspaceId).map(Workspace::governanceSettings).orElse(null);
    }
}
