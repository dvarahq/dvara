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
package com.dvarahq.mcp.core.sync;

import com.dvarahq.gateway.core.mcp.McpServerIdentity;
import com.dvarahq.gateway.core.mcp.McpServerPins;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.upstream.McpServerPinMismatch;

import java.util.List;
import java.util.Map;

/**
 * What a gateway read from a server before any guard ran: the tools and what the server said about itself, or
 * a pin mismatch that stopped the read. A plain value of the MCP plane; a sync job turns it into the job's
 * output.
 *
 * @param tools      the tools as listed; empty on a mismatch
 * @param identity   the name and version the server reported; null when none
 * @param extensions the extensions it declared; null when not known
 * @param ttlMs      the {@code ttlMs} it sent; null when none
 * @param cacheScope the {@code cacheScope} it sent; null when none
 * @param pins       the server's pins after the read: a STDIO command pinned on first start, MCP Apps templates
 * @param mismatch   the pin mismatch that stopped the read; null when the read finished
 */
public record McpToolRead(List<McpToolDefinition> tools, McpServerIdentity identity, Map<String, Object> extensions,
                          Long ttlMs, String cacheScope, McpServerPins pins, McpServerPinMismatch mismatch) {

    public McpToolRead {
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    /** A finished read. */
    public static McpToolRead read(List<McpToolDefinition> tools, McpServerIdentity identity,
                                   Map<String, Object> extensions, Long ttlMs, String cacheScope, McpServerPins pins) {
        return new McpToolRead(tools, identity, extensions, ttlMs, cacheScope, pins, null);
    }

    /** A read a pin mismatch stopped. */
    public static McpToolRead mismatch(McpServerPinMismatch mismatch, McpServerPins pins) {
        return new McpToolRead(List.of(), null, null, null, null, pins, mismatch);
    }

    /** Whether a pin mismatch stopped the read. */
    public boolean pinMismatch() {
        return mismatch != null;
    }
}
