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

public interface McpServerRepository {

    Optional<McpServer> findById(String id);

    List<McpServer> findAll();

    List<McpServer> findByWorkspaceId(String workspaceId);

    /**
     * One page of MCP servers (newest first), optionally scoped to a workspace
     * ({@code workspaceId == null/blank} = all workspaces). Default slices in memory;
     * the JDBC repo overrides with SQL {@code LIMIT/OFFSET}. Pair with {@link #countMatching}.
     */
    default List<McpServer> findPage(String workspaceId, int limit, int offset) {
        return findPage(workspaceId, null, limit, offset);
    }

    /** Total MCP servers matching the same workspace scope as {@link #findPage} (for the page count). */
    default long countMatching(String workspaceId) {
        return countMatching(workspaceId, null);
    }

    /**
     * As {@link #findPage(String, int, int)}, also filtered by owner: a case-insensitive substring of
     * {@link McpServer#getOwner()}. Null or blank = any owner, including none.
     */
    default List<McpServer> findPage(String workspaceId, String owner, int limit, int offset) {
        List<McpServer> matched = matching(workspaceId, owner);
        int start = Math.min(Math.max(0, offset), matched.size());
        int end = Math.min(start + Math.max(0, limit), matched.size());
        return matched.subList(start, end);
    }

    /** Total matching the same filters as {@link #findPage(String, String, int, int)}. */
    default long countMatching(String workspaceId, String owner) {
        return matching(workspaceId, owner).size();
    }

    private List<McpServer> matching(String workspaceId, String owner) {
        List<McpServer> base = workspaceId != null && !workspaceId.isBlank() ? findByWorkspaceId(workspaceId) : findAll();
        return base.stream()
                .filter(s -> com.dvarahq.gateway.core.registry.RegistryOwner.matches(s.getOwner(), owner))
                .toList();
    }

    Optional<McpServer> findByServerIdAndWorkspaceId(String serverId, String workspaceId);

    McpServer save(McpServer server);

    boolean deleteById(String id);
}