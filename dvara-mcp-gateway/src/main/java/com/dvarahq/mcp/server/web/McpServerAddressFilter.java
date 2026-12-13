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

import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;

/**
 * A governed MCP server's own address, {@code /mcp/{serverId}}: the request is forwarded to the native
 * {@code /mcp} servlet with the server named in {@link NativeMcpEndpointFilter#SERVER_ATTR}. See
 * {@link McpServerAddress}.
 *
 * <p>The servlet is mapped at the exact path {@code /mcp}, so {@code /mcp/{serverId}} would reach the DispatcherServlet,
 * which serves the REST surface's deeper paths ({@code /mcp/{serverId}/tools/call}, …) and the registry API
 * ({@code /mcp/v0.1/servers}) and has nothing at one segment. This filter takes exactly one segment after
 * {@code /mcp/} and forwards it. The forward is a new dispatch to {@code /mcp}: {@link NativeMcpEndpointFilter} runs on
 * it as on any {@code /mcp} request (Origin, Accept, no token in the query, the caller's credential and workspace) and
 * then checks the server; the filters that already ran on the request (trace id, access log, metrics) do not run
 * twice. So the address is another door to the same handler and governed chain, never a way round them.
 *
 * <p>Ordered last, so every filter that applies to {@code /mcp/…} has run before the forward.
 */
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class McpServerAddressFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return serverId(request) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String serverId = serverId(request);
        request.setAttribute(NativeMcpEndpointFilter.SERVER_ATTR, serverId);
        request.setAttribute(McpAccessLogFilter.ATTR_SERVER_ID, serverId);
        request.getRequestDispatcher(NativeMcpServerConfiguration.MCP_ENDPOINT).forward(request, response);
    }

    /** The server the request's path addresses, decoded, or {@code null}. */
    private static String serverId(HttpServletRequest request) {
        return McpServerAddress.serverIdOf(UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }
}
