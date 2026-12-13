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

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.dvarahq.gateway.core.trace.RequestIds;

import java.io.IOException;
import java.util.UUID;

/**
 * Echoes/generates {@code X-Trace-Id} and extracts the optional {@code X-Session-Id} on {@code /mcp}. Trace-id
 * priority: client header, then the request span's trace id, then a random one.
 *
 * <p>It runs just inside Spring's server observation filter ({@code HIGHEST_PRECEDENCE + 1}), so the
 * request's span is open here. That span continues the caller's W3C {@code traceparent}, or starts a new trace when
 * there is none or it is malformed. A request with no {@code X-Trace-Id} then gets that span's trace id, and the
 * tool-call row, the audit events, the log lines, the trace and the upstream server's own spans all carry one id.
 * Before, this filter ran first, found no span (and had no tracer), and a random id was recorded that no trace had. An
 * id an outer filter set (the open trace filter, which runs on every path) is replaced by the span's. The A2A plane's
 * filter does the same.
 */
@Component
@Order(McpTraceIdFilter.ORDER)
public class McpTraceIdFilter extends OncePerRequestFilter {

    /** Spelled as the open trace filter spells it; header names are case-insensitive. */
    public static final String HEADER = "X-Trace-ID";
    public static final String ATTR = "traceId";
    public static final String MDC_TRACE_ID = "trace_id";

    /** After the server observation filter ({@code HIGHEST_PRECEDENCE + 1}), whose span is read here. */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 2;

    public static final String SESSION_HEADER = "X-Session-Id";
    public static final String SESSION_ATTR = "sessionId";
    public static final String MDC_SESSION_ID = "session_id";

    private final Tracer tracer;

    /**
     * The constructor Spring uses. The tracer used to be a parameter marked {@code @Autowired(required = false)}
     * beside a no-argument constructor, and with two constructors and neither marked, Spring took the no-argument one:
     * the filter never had a tracer, and the span's trace id was never used.
     */
    @Autowired
    public McpTraceIdFilter(ObjectProvider<Tracer> tracer) {
        this(tracer.getIfAvailable());
    }

    public McpTraceIdFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    public McpTraceIdFilter() {
        this((Tracer) null);
    }

    /**
     * Runs under MCP's own prefix only. Registered at every path, this filter ran ahead of
     * the open trace filter on {@code /v1} and {@code /actuator} too, and set the attribute that
     * filter reads first, so the open check never ran anywhere.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !(path.equals("/mcp") || path.startsWith("/mcp/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        // A caller's id that fails the check is replaced rather than copied into every log line.
        String header = request.getHeader(HEADER);
        boolean callerId = RequestIds.isSafe(header) && !header.isBlank();
        String resolved = request.getAttribute(ATTR) instanceof String r && !r.isBlank() ? r : null;
        String traceId = null;
        if (callerId) {
            // The caller named its id: an id another filter already resolved from it is kept, as the open filter keeps one.
            traceId = resolved != null ? resolved : header;
        }
        // With none, the request span's trace id, over an id an outer filter minted; then a new one.
        if (traceId == null) {
            traceId = spanTraceId();
        }
        if (traceId == null) {
            traceId = resolved;
        }
        if (traceId == null) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }
        request.setAttribute(ATTR, traceId);
        response.setHeader(HEADER, traceId);
        // An outer filter that put a trace id in the MDC removes it itself, after the access-log line written
        // outside this filter has read this one. Only an entry this filter added is removed here.
        boolean outerTraceId = MDC.get(MDC_TRACE_ID) != null;
        MDC.put(MDC_TRACE_ID, traceId);

        String sessionId = request.getHeader(SESSION_HEADER);
        if (RequestIds.isSafe(sessionId)) {
            request.setAttribute(SESSION_ATTR, sessionId);
            MDC.put(MDC_SESSION_ID, sessionId);
        }

        try {
            chain.doFilter(request, response);
        } finally {
            if (!outerTraceId) {
                MDC.remove(MDC_TRACE_ID);
            }
            MDC.remove(MDC_SESSION_ID);
        }
    }

    private String spanTraceId() {
        if (tracer != null) {
            Span currentSpan = tracer.currentSpan();
            if (currentSpan != null) {
                String otelTraceId = currentSpan.context().traceId();
                if (otelTraceId != null && !otelTraceId.isBlank()) {
                    return otelTraceId;
                }
            }
        }
        return null;
    }
}
