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
package com.dvarahq.mcp.core;

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.chain.DefaultMcpFilterChain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class DefaultMcpGatewayService implements McpGatewayService {

    private final List<McpFilter> filters;

    public DefaultMcpGatewayService(List<McpFilter> filters) {
        this.filters = new ArrayList<>(filters);
        this.filters.sort(Comparator.comparingInt(McpFilter::order));
    }

    @Override
    public McpResponse execute(McpRequest request) {
        DefaultMcpFilterChain chain = new DefaultMcpFilterChain(filters);
        return chain.doFilter(request);
    }
}
