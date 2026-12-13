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
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class McpAccessLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(McpAccessLogFilter.class);

    public static final String ATTR_SERVER_ID = "mcp.serverId";
    public static final String ATTR_OPERATION = "mcp.operation";
    public static final String ATTR_LATENCY_MS = "mcp.latencyMs";
    public static final String ATTR_ERROR_CODE = "mcp.errorCode";
    public static final String ATTR_WORKSPACE_ID = "mcp.workspaceId";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The decoded path Spring MVC routes on, so a percent-encoded /mcp/ request is still logged.
        return !GatewayPlane.MCP.owns(
                org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long startTime = System.currentTimeMillis();
        MDC.put("method", request.getMethod());
        MDC.put("path", request.getRequestURI());

        try {
            chain.doFilter(request, response);
        } finally {
            long latencyMs = System.currentTimeMillis() - startTime;
            MDC.put("latency_ms", String.valueOf(latencyMs));
            MDC.put("status", String.valueOf(response.getStatus()));

            putIfPresent(request, ATTR_SERVER_ID, "server_id");
            putIfPresent(request, ATTR_OPERATION, "operation");
            putIfPresent(request, ATTR_LATENCY_MS, "upstream_latency_ms");
            putIfPresent(request, ATTR_ERROR_CODE, "error_code");
            putIfPresent(request, ATTR_WORKSPACE_ID, "workspace_id");
            // McpTraceIdFilter now runs inside this one; with no outer filter holding the id, add it here.
            boolean traceIdAdded = false;
            if (MDC.get(McpTraceIdFilter.MDC_TRACE_ID) == null
                    && request.getAttribute(McpTraceIdFilter.ATTR) instanceof String traceId) {
                MDC.put(McpTraceIdFilter.MDC_TRACE_ID, traceId);
                traceIdAdded = true;
            }

            log.info("MCP request completed");

            if (traceIdAdded) {
                MDC.remove(McpTraceIdFilter.MDC_TRACE_ID);
            }

            MDC.remove("method");
            MDC.remove("path");
            MDC.remove("latency_ms");
            MDC.remove("status");
            MDC.remove("server_id");
            MDC.remove("operation");
            MDC.remove("upstream_latency_ms");
            MDC.remove("error_code");
            MDC.remove("workspace_id");
        }
    }

    private void putIfPresent(HttpServletRequest request, String attrName, String mdcKey) {
        Object value = request.getAttribute(attrName);
        if (value != null) {
            MDC.put(mdcKey, value.toString());
        }
    }
}
