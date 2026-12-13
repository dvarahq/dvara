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

import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrant;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The consents users give on a gateway that runs alone, kept in its memory. They are lost when the gateway restarts,
 * and each user is asked again; other gateways do not see them.
 */
public class InMemoryMcpConsentGrantRepository implements McpConsentGrantRepository {

    private final Map<String, McpConsentGrant> byId = new ConcurrentHashMap<>();

    @Override
    public Optional<McpConsentGrant> find(String workspaceId, String issuer, String userKey, String clientId) {
        return byId.values().stream()
                .filter(g -> Objects.equals(workspaceId, g.workspaceId()) && Objects.equals(issuer, g.issuer())
                        && Objects.equals(userKey, g.userKey()) && Objects.equals(clientId, g.clientId()))
                .findFirst();
    }

    @Override
    public Optional<McpConsentGrant> findById(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<McpConsentGrant> findAll() {
        return byId.values().stream()
                .sorted(Comparator.comparing(McpConsentGrant::grantedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public synchronized McpConsentGrant save(McpConsentGrant grant) {
        McpConsentGrant same = find(grant.workspaceId(), grant.issuer(), grant.userKey(), grant.clientId()).orElse(null);
        String id = grant.id() != null ? grant.id() : same != null ? same.id() : Ids.newId();
        if (same != null && !same.id().equals(id)) {
            byId.remove(same.id());
        }
        McpConsentGrant kept = new McpConsentGrant(id, grant.workspaceId(), grant.issuer(), grant.userKey(),
                grant.clientId(), grant.servers(), grant.userLabel(), grant.grantedAt(), grant.updatedAt());
        byId.put(id, kept);
        return kept;
    }

    @Override
    public boolean delete(String id) {
        return id != null && byId.remove(id) != null;
    }
}
