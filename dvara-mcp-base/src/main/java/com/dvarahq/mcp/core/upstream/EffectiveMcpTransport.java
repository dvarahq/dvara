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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpTransport;

/**
 * The transport a server is actually reached over. Tool calls ({@code McpRoutingFilter}) and tool sync
 * ({@code DefaultMcpToolSyncService}) both read it, so the two cannot disagree.
 *
 * <p>A null transport and the deprecated {@code HTTP_SSE} alias mean {@code REST}: that is how their tool calls
 * have always been routed, and {@code V36} migrated {@code HTTP_SSE} rows to {@code REST}. Sync used to treat a
 * null transport as {@code STREAMABLE_HTTP} and {@code HTTP_SSE} as a native session, so it synced over a
 * protocol the server is never called with, and every {@code HTTP_SSE} sync failed.
 */
public final class EffectiveMcpTransport {

    private EffectiveMcpTransport() {}

    @SuppressWarnings("deprecation")
    public static McpTransport of(McpTransport stored) {
        if (stored == null || stored == McpTransport.HTTP_SSE) {
            return McpTransport.REST;
        }
        return stored;
    }
}
