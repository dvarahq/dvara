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

import java.time.Duration;
import java.util.Optional;

/**
 * The MCP servers the MCP plane looks up on each call, by server id and workspace, held for a short time so that a
 * call does not read the registry every time.
 *
 * <p>The registry filter reads a server through {@link #get}; the configuration refresher drops what is held when a
 * server changes, through {@link #invalidate} or {@link #invalidateAll}. What a cache holds is never newer than its
 * source; it may be older by at most its lifetime, unless it is dropped first.
 *
 * <p>{@link #thisGatewayOnly} is the default where nothing else is installed: this gateway's memory, each entry for a
 * fixed lifetime. A drop reaches this gateway only. An implementation must not throw onto the MCP request path for a
 * reason of its own; a source that throws may pass its exception on.
 */
public interface McpServerCache {

    /** How long an entry holds in the default when no lifetime is given. */
    Duration DEFAULT_LIFETIME = Duration.ofSeconds(30);

    /** Where a cache reads a server it does not hold. */
    @FunctionalInterface
    interface Source {

        /** The server with this id in this workspace, or empty when there is none. */
        Optional<McpServer> find(String serverId, String workspaceId);
    }

    /** The server with this id in this workspace, from the cache or else from the source; empty when there is none. */
    Optional<McpServer> get(String serverId, String workspaceId);

    /** Drops what is held for this server in this workspace, so the next {@link #get} reads the source. */
    void invalidate(String serverId, String workspaceId);

    /** Drops everything held. */
    void invalidateAll();

    /**
     * This gateway's memory, each entry for {@code lifetime}.
     *
     * @param source   where a server not held is read from
     * @param lifetime how long an entry holds; {@link #DEFAULT_LIFETIME} when null, and nothing is held when zero
     */
    static McpServerCache thisGatewayOnly(Source source, Duration lifetime) {
        return new LocalMcpServerCache(source, lifetime, System::currentTimeMillis);
    }
}
