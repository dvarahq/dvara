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
package com.dvarahq.mcp.core.chain;

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;

import java.util.List;
import java.util.Map;

public class DefaultMcpFilterChain implements McpFilterChain {

    private final List<McpFilter> filters;
    private final int index;

    public DefaultMcpFilterChain(List<McpFilter> filters) {
        this(filters, 0);
    }

    private DefaultMcpFilterChain(List<McpFilter> filters, int index) {
        this.filters = filters;
        this.index = index;
    }

    @Override
    public McpResponse doFilter(McpRequest request) {
        if (index >= filters.size()) {
            return McpResponse.builder()
                    .httpStatus(500)
                    .body(Map.of("error", "No terminal filter in chain"))
                    .errorCode("mcp_internal_error")
                    .errorMessage("No terminal filter in chain")
                    .build();
        }
        McpFilterChain next = new DefaultMcpFilterChain(filters, index + 1);
        return filters.get(index).filter(request, next);
    }
}
