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

import java.util.List;
import java.util.Optional;

/**
 * Repository for {@link VirtualMcpServer}s. JDBC-backed in the licensed persistence module; workspace-scoped —
 * every read filters by {@code workspace_id} (no cross-workspace virtual servers). Virtual servers have no
 * NoOp/in-memory default: like the other MCP config repositories they require a datasource.
 */
public interface VirtualMcpServerRepository {

    Optional<VirtualMcpServer> findById(String id);

    List<VirtualMcpServer> findByWorkspaceId(String workspaceId);

    /** Resolve by the selector name within a workspace (the header / REST-path lookup on the hot path). */
    Optional<VirtualMcpServer> findByNameAndWorkspaceId(String name, String workspaceId);

    VirtualMcpServer save(VirtualMcpServer virtualServer);

    boolean deleteById(String id);
}