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

import com.dvarahq.gateway.core.mcp.VirtualMcpServer;
import com.dvarahq.gateway.core.mcp.VirtualMcpServerRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The virtual MCP servers of a gateway that runs alone, from {@code gateway.yaml}'s {@code mcp.virtual_servers}.
 * A save is kept in this gateway's memory only, as {@link FileMcpServerRepository} explains.
 */
public class FileVirtualMcpServerRepository implements VirtualMcpServerRepository {

    private final Map<String, VirtualMcpServer> byId = new ConcurrentHashMap<>();

    public FileVirtualMcpServerRepository(List<VirtualMcpServer> virtualServers) {
        virtualServers.forEach(v -> byId.put(v.getId(), v));
    }

    @Override
    public Optional<VirtualMcpServer> findById(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<VirtualMcpServer> findByWorkspaceId(String workspaceId) {
        return byId.values().stream().filter(v -> Objects.equals(workspaceId, v.getWorkspaceId()))
                .sorted(Comparator.comparing(VirtualMcpServer::getName)).toList();
    }

    @Override
    public Optional<VirtualMcpServer> findByNameAndWorkspaceId(String name, String workspaceId) {
        return byId.values().stream()
                .filter(v -> Objects.equals(name, v.getName()) && Objects.equals(workspaceId, v.getWorkspaceId()))
                .findFirst();
    }

    @Override
    public VirtualMcpServer save(VirtualMcpServer virtualServer) {
        if (virtualServer.getId() == null) {
            virtualServer.setId(virtualServer.getWorkspaceId() + ":" + virtualServer.getName());
        }
        byId.put(virtualServer.getId(), virtualServer);
        return virtualServer;
    }

    /** Takes the virtual servers the file now declares. */
    public synchronized void replaceAll(List<VirtualMcpServer> virtualServers) {
        byId.clear();
        virtualServers.forEach(v -> byId.put(v.getId(), v));
    }

    @Override
    public boolean deleteById(String id) {
        return id != null && byId.remove(id) != null;
    }
}
