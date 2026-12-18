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

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerPins;
import com.dvarahq.gateway.core.mcp.McpStdioFingerprint;
import com.dvarahq.gateway.core.mcp.McpTransport;

/**
 * Whether an MCP server is pinned to what it runs. The gateway refuses an unpinned server when its workspace asks for
 * that, and a page that lists the servers such a setting would stop uses this same rule, so the two never disagree.
 */
public final class UnpinnedServers {

    private UnpinnedServers() {}

    /** Why the server is not pinned, or null when it is. */
    public static String reason(McpServer server) {
        McpTransport transport = EffectiveMcpTransport.of(server.getTransport());
        McpServerPins pins = server.getPins();
        return switch (transport) {
            case STDIO -> {
                McpStdioFingerprint stdio = pins != null ? pins.getStdio() : null;
                if (stdio != null && stdio.takenFor(server.getCommand(), server.getArgs())) {
                    yield null;
                }
                String recorded = pins != null ? pins.getStdioUnpinned() : null;
                yield recorded != null && !recorded.isBlank() && !StdioFingerprints.awaitsGateway(recorded)
                        ? recorded : "no pin is held for its command";
            }
            case STREAMABLE_HTTP, SSE -> pins != null && pins.getTlsKeySha256() != null
                    && !pins.getTlsKeySha256().isBlank() ? null : "no TLS key is pinned";
            default -> "a " + transport + " server cannot be pinned";
        };
    }
}
