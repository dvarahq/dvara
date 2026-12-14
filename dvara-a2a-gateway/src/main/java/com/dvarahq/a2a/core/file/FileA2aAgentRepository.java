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
package com.dvarahq.a2a.core.file;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The A2A agents of a gateway that runs alone, from {@code gateway.yaml}. A save (a fetched card, a
 * reachability probe) is kept in memory until the next start.
 */
public class FileA2aAgentRepository implements A2aAgentRepository {

    private final Map<String, A2aAgent> byId = new ConcurrentHashMap<>();

    public FileA2aAgentRepository(List<A2aAgent> agents) {
        agents.forEach(a -> byId.put(a.getId(), a));
    }

    @Override
    public Optional<A2aAgent> findById(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<A2aAgent> findAll() {
        return byId.values().stream().sorted(Comparator.comparing(A2aAgent::getId)).toList();
    }

    @Override
    public List<A2aAgent> findByWorkspaceId(String workspaceId) {
        return findAll().stream().filter(a -> Objects.equals(workspaceId, a.getWorkspaceId())).toList();
    }

    @Override
    public Optional<A2aAgent> findByAgentIdAndWorkspaceId(String agentId, String workspaceId) {
        return byId.values().stream()
                .filter(a -> Objects.equals(agentId, a.getAgentId()) && Objects.equals(workspaceId, a.getWorkspaceId()))
                .findFirst();
    }

    @Override
    public A2aAgent save(A2aAgent agent) {
        A2aAgent kept = agent.getId() == null
                ? agent.toBuilder().id(agent.getWorkspaceId() + ":" + agent.getAgentId()).build()
                : agent;
        byId.put(kept.getId(), kept);
        return kept;
    }

    @Override
    public boolean deleteById(String id) {
        return id != null && byId.remove(id) != null;
    }
}
