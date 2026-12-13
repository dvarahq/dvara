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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.mcp.server.metrics.McpMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class McpMetricsFilter extends OncePerRequestFilter {

    private final McpMetrics mcpMetrics;

    public McpMetricsFilter(McpMetrics mcpMetrics) {
        this.mcpMetrics = mcpMetrics;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The decoded path Spring MVC routes on, so a percent-encoded /mcp/ request is still counted.
        return !GatewayPlane.MCP.owns(
                org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long startTime = System.currentTimeMillis();

        try {
            chain.doFilter(request, response);
        } finally {
            long latencyMs = System.currentTimeMillis() - startTime;

            String workspaceId = attrString(request, McpAccessLogFilter.ATTR_WORKSPACE_ID);
            String serverId = attrString(request, McpAccessLogFilter.ATTR_SERVER_ID);
            String operation = attrString(request, McpAccessLogFilter.ATTR_OPERATION);
            String errorCode = attrString(request, McpAccessLogFilter.ATTR_ERROR_CODE);
            String status = String.valueOf(response.getStatus());

            mcpMetrics.recordRequest(workspaceId, serverId, operation, status, errorCode, Duration.ofMillis(latencyMs));

            if (errorCode != null) {
                mcpMetrics.recordError(serverId, errorCode);
            }
        }
    }

    private String attrString(HttpServletRequest request, String attr) {
        Object value = request.getAttribute(attr);
        return value != null ? value.toString() : null;
    }
}
