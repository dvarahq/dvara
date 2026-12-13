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

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;

/**
 * Records an MCP tool call's result after the response-side filters have acted on it.
 *
 * <p>Order 590 puts it outside the PII (600) and injection (650) filters, so the result carries what the caller
 * received. The audit filter at 700 still decides whether there is a result to record; see
 * {@link McpAuditPreFilter#recordingFinalOutcome}.</p>
 */
public class McpAuditResultFilter implements McpFilter {

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        return McpAuditPreFilter.recordingFinalOutcome(request, chain);
    }

    @Override
    public int order() {
        return 590;
    }
}
