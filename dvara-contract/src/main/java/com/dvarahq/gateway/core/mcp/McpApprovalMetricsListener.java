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
package com.dvarahq.gateway.core.mcp;

/**
 * Callback interface for recording MCP approval gate metrics.
 * Bridges the agentic module (no Micrometer) to the MCP plane's metrics in mcp-gateway-core.
 */
public interface McpApprovalMetricsListener {

    McpApprovalMetricsListener NOOP = new McpApprovalMetricsListener() {
        @Override public void onApprovalRequested(String workspace, String serverId, String toolName) { }
        @Override public void onApprovalGranted(String workspace) { }
        @Override public void onApprovalDenied(String workspace) { }
        @Override public void onApprovalTimeout(String workspace) { }
    };

    void onApprovalRequested(String workspace, String serverId, String toolName);

    void onApprovalGranted(String workspace);

    void onApprovalDenied(String workspace);

    void onApprovalTimeout(String workspace);
}