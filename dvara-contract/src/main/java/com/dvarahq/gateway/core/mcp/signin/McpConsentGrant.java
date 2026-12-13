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
package com.dvarahq.gateway.core.mcp.signin;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What one user allowed one OAuth client to use on the MCP plane, in one workspace. The user is named the way
 * the identity provider names them ({@code issuer} and the provider's user claim), the client the way its tokens do.
 * A grant lists servers; each server allows all its tools or the ones named.
 *
 * @param id          the grant's id
 * @param workspaceId the workspace the tokens name
 * @param issuer      the identity provider's issuer
 * @param userKey     the user, by the provider's user claim ({@code sub}, Entra's {@code oid}, Okta's {@code uid})
 * @param clientId    the OAuth client, as its tokens name it
 * @param servers     what the client may use
 * @param userLabel   how the page shows the user (email or name from the sign-in); may be null
 * @param grantedAt   when the user first allowed this client
 * @param updatedAt   when the grant last changed
 */
public record McpConsentGrant(String id, String workspaceId, String issuer, String userKey, String clientId,
                              List<ServerGrant> servers, String userLabel, Instant grantedAt, Instant updatedAt) {

    /** One server in a grant: all its tools, or the tools named. */
    public record ServerGrant(String serverId, boolean allTools, List<String> tools) {

        public ServerGrant {
            tools = allTools || tools == null ? List.of() : List.copyOf(new LinkedHashSet<>(tools));
        }

        public boolean covers(String tool) {
            return allTools || tool == null || tools.contains(tool);
        }
    }

    public McpConsentGrant {
        servers = servers == null ? List.of() : List.copyOf(servers);
    }

    /** The server's entry, if the grant has one. */
    public Optional<ServerGrant> server(String serverId) {
        return servers.stream().filter(s -> s.serverId().equals(serverId)).findFirst();
    }

    /**
     * Whether the client may use {@code serverId}: a tool call needs the tool covered; any other use of the server
     * (reading a resource, getting a prompt) needs the server in the grant.
     */
    public boolean covers(String serverId, String tool) {
        return server(serverId).map(s -> s.covers(tool)).orElse(false);
    }

    /**
     * This grant with {@code added} merged in: all tools wins over a list, and two lists join. The other servers stay.
     */
    public McpConsentGrant plus(ServerGrant added, Instant now) {
        Map<String, ServerGrant> next = new LinkedHashMap<>();
        servers.forEach(s -> next.put(s.serverId(), s));
        ServerGrant old = next.get(added.serverId());
        if (old == null || added.allTools()) {
            next.put(added.serverId(), added);
        } else if (!old.allTools()) {
            Set<String> tools = new LinkedHashSet<>(old.tools());
            tools.addAll(added.tools());
            next.put(added.serverId(), new ServerGrant(added.serverId(), false, new ArrayList<>(tools)));
        }
        return new McpConsentGrant(id, workspaceId, issuer, userKey, clientId, new ArrayList<>(next.values()),
                userLabel, grantedAt, now);
    }

    /** One line per server, for pages and audit: {@code notes: all tools} or {@code notes: search, summarise}. */
    public List<String> summary() {
        return servers.stream().map(s -> s.serverId() + ": " + (s.allTools() ? "all tools" : String.join(", ", s.tools())))
                .toList();
    }
}
