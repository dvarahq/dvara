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
package com.dvarahq.mcp.core.file;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The MCP servers of a gateway that runs alone, from {@code gateway.yaml}'s {@code mcp.servers}.
 *
 * <p>A save (the tool sync writing a server's tool catalogue, for one) is kept in this gateway's memory and lost
 * when it restarts; the file is never written. When the file changes, {@link #replaceAll} takes its servers.
 */
public class FileMcpServerRepository implements McpServerRepository {

    private final Map<String, McpServer> byId = new ConcurrentHashMap<>();

    public FileMcpServerRepository(List<McpServer> servers) {
        servers.forEach(s -> byId.put(s.getId(), s));
    }

    @Override
    public Optional<McpServer> findById(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<McpServer> findAll() {
        return byId.values().stream().sorted(Comparator.comparing(McpServer::getId)).toList();
    }

    @Override
    public List<McpServer> findByWorkspaceId(String workspaceId) {
        return findAll().stream().filter(s -> Objects.equals(workspaceId, s.getWorkspaceId())).toList();
    }

    @Override
    public Optional<McpServer> findByServerIdAndWorkspaceId(String serverId, String workspaceId) {
        return byId.values().stream()
                .filter(s -> Objects.equals(serverId, s.getServerId()) && Objects.equals(workspaceId, s.getWorkspaceId()))
                .findFirst();
    }

    @Override
    public McpServer save(McpServer server) {
        McpServer kept = server.getId() == null
                ? server.toBuilder().id(server.getWorkspaceId() + ":" + server.getServerId()).build()
                : server;
        byId.put(kept.getId(), kept);
        return kept;
    }

    /**
     * Takes the servers the file now declares. A server the file lists with no tools keeps the catalogue this gateway
     * learned for it, if it points at the same place; every other server is dropped.
     */
    public synchronized void replaceAll(List<McpServer> servers) {
        Map<String, McpServer> next = new java.util.HashMap<>();
        for (McpServer s : servers) {
            McpServer old = byId.get(s.getId());
            boolean samePlace = old != null && Objects.equals(old.getTransport(), s.getTransport())
                    && Objects.equals(old.getUrl(), s.getUrl()) && Objects.equals(old.getCommand(), s.getCommand());
            next.put(s.getId(), s.getToolCatalog() == null && samePlace && old.getToolCatalog() != null
                    ? s.toBuilder().toolCatalog(old.getToolCatalog()).build()
                    : s);
        }
        byId.keySet().retainAll(next.keySet());
        byId.putAll(next);
    }

    @Override
    public boolean deleteById(String id) {
        return id != null && byId.remove(id) != null;
    }
}
