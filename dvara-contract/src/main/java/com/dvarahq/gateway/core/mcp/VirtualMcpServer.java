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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * A virtual MCP server — a named, workspace-scoped bundle that composes a curated, namespaced
 * subset of tools drawn from several member MCP servers into one endpoint (à la IBM ContextForge).
 *
 * <p>A native client selects a virtual server by name (the {@code X-Dvara-Virtual-Server} header on the
 * northbound {@code /mcp} endpoint, or the {@code /mcp/{name}/…} REST path). Its {@code tools/list} is
 * the union of its {@link #memberServerIds}' catalogs filtered to {@link #toolAllowList} (default-deny),
 * namespaced with the existing {@code {serverId}__{tool}} scheme; a {@code tools/call} to an allow-listed
 * tool routes to the owning member through the unchanged governance chain. v1 is workspace-scoped with no
 * nesting (a member cannot itself be a virtual server).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class VirtualMcpServer {

    private String id;
    private String workspaceId;

    /** Selector name, unique per workspace — used in the {@code X-Dvara-Virtual-Server} header / REST path. */
    private String name;

    /** The {@code mcp_servers.server_id}s this virtual server composes. */
    private List<String> memberServerIds;

    /** Allow-listed namespaced tool names ({@code {serverId}__{tool}}). Default-deny: only these are exposed. */
    private Set<String> toolAllowList;

    private McpServerStatus status;
    private int version;
    private Instant createdAt;
    private Instant updatedAt;
}