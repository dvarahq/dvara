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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.mcp.McpCallCap;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;

/**
 * The MCP plane's cap check: hands each call to the installed {@link McpCallCap}, which runs it or refuses it.
 *
 * <p>With no cap installed it holds {@link McpCallCap#NONE}, so every call goes on and nothing is counted. A build
 * that installs a cap gets it here, at the same place in the chain: before the budget filter (450), so a monthly
 * cap stops a call before per-request work.
 */
public class McpCallCapFilter implements McpFilter {

    /** Before the budget filter (450). */
    static final int ORDER = 440;

    private final McpCallCap cap;

    public McpCallCapFilter(McpCallCap cap) {
        this.cap = cap != null ? cap : McpCallCap.NONE;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        return cap.apply(request.getWorkspaceId(), request.getServerId(), () -> chain.doFilter(request));
    }

    @Override
    public int order() {
        return ORDER;
    }

    /** The cap this filter asks: {@link McpCallCap#NONE} when none is installed. */
    public McpCallCap cap() {
        return cap;
    }
}
