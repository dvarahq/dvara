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
package com.dvarahq.a2a.server.web;

import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

/**
 * Request count and duration for every {@code /a2a/**} request, modelled on {@code McpMetricsFilter}.
 *
 * <ul>
 *   <li>{@code a2a_requests_total{workspace, operation, status, error_code, rpc_code}}</li>
 *   <li>{@code a2a_request_duration_seconds{operation, status}}</li>
 * </ul>
 *
 * <p>Every label is bounded: the operation comes from a fixed set, the status is the HTTP status, the error code is
 * one of the plane's codes, {@code rpc_code} the JSON-RPC error code the answer carried ({@code none} for an answer
 * that is not a JSON-RPC error; such an error is answered with status 200 by default, so this and
 * {@code error_code} say what was refused, not {@code status}), and the workspace is the caller's resolved workspace ({@code unknown} before
 * authentication). Agent ids, task ids, session ids and raw paths are never labels. The per-hop
 * {@code a2a_hops_total} stays: it counts governed hops by target agent, this counts requests, refused ones
 * included.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class A2aMetricsFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aMetricsFilter.class);
    private static final String UNKNOWN = "unknown";

    private final ObjectProvider<MeterRegistry> registry;

    public A2aMetricsFilter(ObjectProvider<MeterRegistry> registry) {
        this.registry = registry;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !GatewayPlane.A2A.owns(A2aAccessLogFilter.path(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long startNanos = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            MeterRegistry meters = registry.getIfAvailable();
            if (meters != null) {
                record(meters, request, response.getStatus(), Duration.ofNanos(System.nanoTime() - startNanos));
            }
        }
    }

    static void record(MeterRegistry meters, HttpServletRequest request, int status, Duration duration) {
        try {
            String operation = A2aAccessLogFilter.operation(request);   // The JSON-RPC endpoint too
            A2aRequest a2a = request.getAttribute(A2aAccessLogFilter.ATTR_REQUEST) instanceof A2aRequest r ? r : null;
            String workspace = a2a != null && a2a.getWorkspaceId() != null ? a2a.getWorkspaceId() : UNKNOWN;
            String errorCode = A2aAccessLogFilter.errorCode(request);
            Integer rpcCode = A2aAccessLogFilter.rpcCode(request);
            Counter.builder("a2a_requests_total")
                    .description("Requests to the A2A plane, refused ones included")
                    .tag("workspace", workspace)
                    .tag("operation", operation)
                    .tag("status", String.valueOf(status))
                    .tag("error_code", errorCode != null ? errorCode : "none")
                    .tag("rpc_code", rpcCode != null ? String.valueOf(rpcCode) : "none")
                    .register(meters)
                    .increment();
            Timer.builder("a2a_request_duration_seconds")
                    .description("A2A plane request duration, allowed and refused")
                    .tag("operation", operation)
                    .tag("status", String.valueOf(status))
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(meters)
                    .record(duration);
        } catch (RuntimeException e) {
            // A metrics failure must never break the request it describes (the McpMetrics rule).
            log.warn("Failed to record A2A request metrics: {}", e.getClass().getSimpleName());
        }
    }
}
