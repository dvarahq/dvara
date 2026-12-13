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
import java.util.Map;

public interface McpToolSyncService {

    List<McpToolDefinition> syncTools(McpServer server);

    /**
     * What the last {@link #syncTools} of this server did with the caching hints the server sent, as audit
     * payload fields, and forgets it: {@code cache_decision}, and {@code upstream_ttl_ms} / {@code upstream_cache_scope}
     * when the server sent them. Empty when nothing was recorded. The catalog is a security artifact, so a server's
     * {@code ttlMs} never sets how long it is kept: it is kept until the next sync.
     */
    default Map<String, Object> takeCacheDecision(McpServer server) {
        return Map.of();
    }
}
