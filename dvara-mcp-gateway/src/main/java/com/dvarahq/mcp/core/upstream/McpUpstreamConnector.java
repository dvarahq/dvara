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

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;

/**
 * Forwards a governed {@link McpRequest} to its resolved upstream MCP server and maps the
 * upstream reply to an {@link McpResponse}. Selected per request by the server's
 * {@code transport}.
 *
 * <p>Two implementations:
 * <ul>
 *   <li>{@link RestMcpUpstreamConnector} — the legacy bespoke REST shape
 *       ({@code POST <url>/tools/call}); the default for {@code transport=REST}.</li>
 *   <li>{@link NativeMcpUpstreamConnector} — native MCP (JSON-RPC over Streamable HTTP /
 *       SSE / stdio) via the MCP Java SDK client.</li>
 * </ul>
 *
 * <p>Implementations must not throw on upstream failure — they return an error
 * {@link McpResponse} (non-2xx {@code httpStatus} + {@code errorCode}/{@code errorMessage})
 * so the governance filter chain and audit path see a normal response.
 */
public interface McpUpstreamConnector {

    McpResponse forward(McpRequest request);
}
