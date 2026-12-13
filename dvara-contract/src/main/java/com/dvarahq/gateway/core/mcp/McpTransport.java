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

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;

/**
 * Upstream transport for a registered MCP server. Drives the southbound connector
 * selection (Workstream I / native MCP protocol support).
 *
 * <p>Until native MCP landed, the proxy only ever spoke bespoke {@link #REST}
 * regardless of this field (it was dead code). A migration, part of the migration baseline, moved existing
 * {@code HTTP_SSE} rows to {@link #REST}; the legacy value is retained as a
 * deprecated alias so pre-existing callers keep compiling, and is removed in a
 * follow-up cleanup.
 */
public enum McpTransport {

    /**
     * Bespoke REST shape ({@code POST <url>/tools/call}, {@code /tools/list}) — the
     * only protocol the proxy spoke before native MCP. Default for migrated rows.
     */
    REST,

    /** Native MCP over Streamable HTTP (spec {@code 2025-06-18}). The modern default. */
    STREAMABLE_HTTP,

    /** Native MCP over the legacy HTTP+SSE transport (spec {@code 2024-11-05}). */
    SSE,

    /** Native MCP over stdio (local subprocess; single-pod / sidecar only). */
    STDIO,

    /**
     * REST/OpenAPI bridge (C1) — the upstream is a plain REST API, not an MCP
     * server. DVARA synthesizes governed MCP tools from the server's stored OpenAPI spec
     * ({@code tools/list}) and maps {@code tools/call} to an HTTP request. Handled by
     * {@code RestBridgeUpstreamConnector}, not the native MCP client.
     */
    REST_BRIDGE,

    /**
     * @deprecated Legacy alias retained only for back-compat; behaves as {@link #REST}.
     * Existing rows were migrated to {@code REST} by a migration now in the baseline. Removed in a follow-up.
     */
    @Deprecated
    HTTP_SSE;

    /**
     * The transports offered as choices in a UI dropdown — every value except those marked
     * {@link Deprecated} (i.e. {@link #HTTP_SSE}). The single source of truth for both the Console and
     * the Portal MCP-server forms, so the two surfaces can't drift. A server whose stored transport is
     * a deprecated alias is still <em>preserve-selected</em> by the form; this only governs which
     * transports are offered as new choices.
     */
    public static List<McpTransport> selectable() {
        return Arrays.stream(values()).filter(t -> !t.isDeprecated()).toList();
    }

    /** True if this constant is annotated {@link Deprecated}. */
    public boolean isDeprecated() {
        try {
            Field field = McpTransport.class.getField(name());
            return field.isAnnotationPresent(Deprecated.class);
        } catch (NoSuchFieldException e) {
            return false; // unreachable — name() is always a declared constant
        }
    }
}