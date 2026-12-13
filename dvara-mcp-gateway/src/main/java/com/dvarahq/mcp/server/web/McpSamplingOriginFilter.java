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

import com.dvarahq.gateway.core.mcp.McpSamplingOrigin;
import com.dvarahq.mcp.core.input.McpSamplingTickets;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Marks a sampling model call on the LLM plane with the MCP server that asked for it.
 *
 * <p>The gateway answers a tool server's sampling request with its own {@code POST /v1/chat/completions}, carrying a
 * one-call ticket ({@link McpSamplingTickets#HEADER}). For a ticket this process issued and has not closed, this filter
 * holds the origin on the request's thread ({@link McpSamplingOrigin}) for as long as the request is served. The audit
 * enricher then adds {@code origin}, {@code mcp_server_id}, {@code mcp_operation} and, where there is one,
 * {@code mcp_tool_name} and {@code mcp_task_ref} to the {@code GATEWAY_RESPONSE} record, and to any other event the
 * request writes in the same workspace. A missing, unknown or closed ticket changes nothing: the call is served and
 * recorded as any other.</p>
 *
 * <p>Order {@code HIGHEST_PRECEDENCE + 2}: outside the open audit filter ({@code + 3}), which writes the record in its
 * {@code finally}, so the origin is still held when the record is written. Only on {@code /v1/chat/completions}, the one
 * path the executor calls; the model call is never streamed, so it is served on one thread.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class McpSamplingOriginFilter extends OncePerRequestFilter {

    static final String PATH = "/v1/chat/completions";

    private final ObjectProvider<McpSamplingTickets> tickets;

    public McpSamplingOriginFilter(ObjectProvider<McpSamplingTickets> tickets) {
        this.tickets = tickets;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !PATH.equals(path) || request.getHeader(McpSamplingTickets.HEADER) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        McpSamplingTickets issued = tickets.getIfAvailable();
        McpSamplingOrigin origin = issued != null ? issued.find(request.getHeader(McpSamplingTickets.HEADER)) : null;
        if (origin == null) {
            chain.doFilter(request, response);
            return;
        }
        try (McpSamplingOrigin.Scope ignored = McpSamplingOrigin.open(origin)) {
            chain.doFilter(request, response);
        }
    }
}
