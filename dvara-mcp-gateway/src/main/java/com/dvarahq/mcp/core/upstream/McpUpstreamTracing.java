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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.common.McpTransportContext;
import org.springframework.http.client.ClientHttpRequestInterceptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * W3C Trace Context on every call to an upstream MCP server, so a tool call and the server that ran it are in
 * one trace. The same rules as the A2A plane ({@code docs/adr/MCP-TRACE-CONTEXT.md}).
 *
 * <p>The incoming {@code traceparent} is continued by the server span Spring opens for the request. This class does
 * the outbound half: one {@value #SPAN_NAME} CLIENT span per upstream call, a child of that request's span, whose
 * context the call carries to the server:
 * <ul>
 *   <li>{@code STREAMABLE_HTTP} and the legacy {@code SSE}: the {@code traceparent} and {@code tracestate} headers, on
 *       every request the call sends ({@link #customizer}, through the SDK's transport context, so the header is right
 *       on a session that callers share).</li>
 *   <li>MCP {@code 2026-07-28}, over HTTP and STDIO: also {@code params._meta.traceparent} and
 *       {@code params._meta.tracestate} ({@link #putMeta}), the keys that revision reserves "for OpenTelemetry trace
 *       context propagation".</li>
 *   <li>{@code REST} and {@code REST_BRIDGE}: Spring's instrumented {@code RestClient} sends the headers;
 *       {@link #interceptor} removes {@code baggage}, holds {@code tracestate} to its limit and adds the headers when
 *       the client has no instrumentation.</li>
 *   <li>A STDIO server on a handshake revision gets nothing: {@code 2025-11-25} and earlier define no place for it.</li>
 * </ul>
 *
 * <p>Only those two values are sent. {@code baggage} is never forwarded: it is free text from the caller, and the
 * server is a different party. A {@code tracestate} longer than {@value #MAX_TRACESTATE} characters (the W3C limit)
 * is not sent. Neither is read for any decision.
 *
 * <p>Span tags. Low cardinality: {@code mcp.server_id}, {@code mcp.method} (the operation, such as
 * {@code tools/call}, the same on every revision), {@code mcp.transport}, {@code mcp.revision} (the revision the server
 * was called on), {@code outcome}, {@code mcp.error_code}. On the span only: {@code mcp.tool} and
 * {@code http.response.status_code}. A span made through the {@link Tracer} creates no metric, so none of these becomes
 * a metric label.
 *
 * <p>The call's headers are held for the thread that makes it ({@link #current}), from {@link #start} until the call
 * is closed. Every place that sends reads them there, on that thread; the SDK reads them when the call subscribes, on
 * the same thread, and carries them to its own threads in its transport context. With no tracer, nothing is held and
 * every call goes out as before.
 */
public final class McpUpstreamTracing {

    /** The span name of one call to an upstream server. */
    public static final String SPAN_NAME = "mcp.upstream";
    /** The W3C limit on {@code tracestate}: 512 characters. A longer one is not forwarded. */
    public static final int MAX_TRACESTATE = 512;

    static final String TRACEPARENT = "traceparent";
    static final String TRACESTATE = "tracestate";
    static final String BAGGAGE = "baggage";
    private static final List<String> FORWARDED = List.of(TRACEPARENT, TRACESTATE);

    /** The key the trace headers are kept under in the SDK's transport context. */
    static final String CONTEXT_KEY = "dvara.trace";

    /** No tracing: calls make no span and carry no trace context. */
    public static final McpUpstreamTracing NONE = new McpUpstreamTracing(null, null);

    private static final ThreadLocal<Map<String, String>> CURRENT = new ThreadLocal<>();

    private final Tracer tracer;
    private final Propagator propagator;

    public McpUpstreamTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer == null || tracer == Tracer.NOOP ? null : tracer;
        this.propagator = propagator;
    }

    public static McpUpstreamTracing orNone(McpUpstreamTracing tracing) {
        return tracing != null ? tracing : NONE;
    }

    /**
     * Starts the span of a call to {@code server}, a child of the current span, and holds its trace context for this
     * thread until the returned call is closed. Never null.
     */
    public Call start(McpRequest request, McpServer server) {
        if (tracer == null) {
            return Call.NONE;
        }
        Span.Builder builder = tracer.spanBuilder().name(SPAN_NAME).kind(Span.Kind.CLIENT);
        tag(builder, "mcp.server_id", request.getServerId() != null ? request.getServerId()
                : server != null ? server.getServerId() : null);
        tag(builder, "mcp.method", request.getOperation());
        tag(builder, "mcp.transport", server != null ? EffectiveMcpTransport.of(server.getTransport()).name() : null);
        tag(builder, "mcp.tool", request.getToolName());
        Span span = builder.start();
        Map<String, String> headers = new LinkedHashMap<>();
        if (propagator != null) {
            inject(propagator, span.context(), headers::put);
        }
        Map<String, String> previous = CURRENT.get();
        CURRENT.set(Map.copyOf(headers));
        return new Call(span, tracer.withSpan(span), previous, request);
    }

    /** The trace context of the upstream call this thread is making: {@code traceparent} and maybe {@code tracestate}. */
    public static Map<String, String> current() {
        Map<String, String> headers = CURRENT.get();
        return headers != null ? headers : Map.of();
    }

    /**
     * Puts the call's trace context into a {@code 2026-07-28} request's {@code _meta}, replacing any there. Nothing is
     * put when no call is traced.
     */
    static void putMeta(Map<String, Object> meta) {
        meta.remove(BAGGAGE);
        Map<String, String> headers = current();
        if (headers.isEmpty()) {
            return;
        }
        meta.remove(TRACEPARENT);
        meta.remove(TRACESTATE);
        meta.putAll(headers);
    }

    /** The SDK's transport context for one call, made on the calling thread: it carries the call's trace headers. */
    static McpTransportContext transportContext() {
        Map<String, String> headers = current();
        return headers.isEmpty() ? McpTransportContext.EMPTY : McpTransportContext.create(Map.of(CONTEXT_KEY, headers));
    }

    /** {@code delegate}, then the trace headers of the call that sent the request. */
    static McpSyncHttpClientRequestCustomizer customizer(McpSyncHttpClientRequestCustomizer delegate) {
        return (builder, method, uri, body, context) -> {
            delegate.customize(builder, method, uri, body, context);
            if (context != null && context.get(CONTEXT_KEY) instanceof Map<?, ?> headers) {
                headers.forEach((k, v) -> builder.setHeader(String.valueOf(k), String.valueOf(v)));
            }
        };
    }

    /**
     * For the {@code REST} and {@code REST_BRIDGE} clients. Spring's instrumentation has already written the current
     * context into the request; {@code baggage} is removed, a {@code tracestate} over the limit is removed, and with no
     * instrumentation the call's own context is written.
     */
    public static ClientHttpRequestInterceptor interceptor() {
        return (request, body, execution) -> {
            var headers = request.getHeaders();
            headers.remove(BAGGAGE);
            String state = headers.getFirst(TRACESTATE);
            if (state != null && (state.isEmpty() || state.length() > MAX_TRACESTATE)) {
                headers.remove(TRACESTATE);
            }
            if (headers.getFirst(TRACEPARENT) == null) {
                current().forEach(headers::set);
            }
            return execution.execute(request, body);
        };
    }

    /** Writes {@code context} as {@code traceparent} and {@code tracestate} only, the latter within its limit. */
    static void inject(Propagator propagator, TraceContext context, BiConsumer<String, String> header) {
        propagator.inject(context, header, (carrier, key, value) -> {
            if (key == null || value == null || !FORWARDED.contains(key.toLowerCase(Locale.ROOT))) {
                return;
            }
            if (TRACESTATE.equalsIgnoreCase(key) && (value.isEmpty() || value.length() > MAX_TRACESTATE)) {
                return;
            }
            carrier.accept(key.toLowerCase(Locale.ROOT), value);
        });
    }

    private static void tag(Span.Builder span, String key, String value) {
        if (value != null && !value.isBlank()) {
            span.tag(key, value);
        }
    }

    /** One upstream call: its span, in scope on the calling thread until closed. */
    public static final class Call implements AutoCloseable {

        static final Call NONE = new Call(null, null, null, null);

        private final Span span;
        private final Tracer.SpanInScope scope;
        private final Map<String, String> previous;
        private final McpRequest request;
        private boolean ended;

        private Call(Span span, Tracer.SpanInScope scope, Map<String, String> previous, McpRequest request) {
            this.span = span;
            this.scope = scope;
            this.previous = previous;
            this.request = request;
        }

        /** True when this call has a span (tracing is on). */
        public boolean recording() {
            return span != null;
        }

        /** Records the call's outcome: its status and error code, and the revision the server was called on. */
        public void outcome(McpResponse response) {
            if (span == null || response == null) {
                return;
            }
            if (response.getHttpStatus() > 0) {
                span.tag("http.response.status_code", String.valueOf(response.getHttpStatus()));
            }
            String code = response.getErrorCode();
            span.tag("outcome", code == null && response.getHttpStatus() < 400 ? "success" : "error");
            if (code != null && !code.isBlank()) {
                span.tag("mcp.error_code", code);
            }
        }

        /** Records a call that failed with an exception. */
        public void error(Throwable failure) {
            if (span != null) {
                span.tag("outcome", "error");
                span.error(failure);
            }
        }

        /** Ends the span and stops holding its context on this thread. Later calls do nothing. */
        @Override
        public void close() {
            if (span == null || ended) {
                return;
            }
            ended = true;
            String revision = request.getUpstreamProtocolVersion();
            if (revision != null && !revision.isBlank()) {
                span.tag("mcp.revision", revision);
            }
            try {
                scope.close();
            } finally {
                if (previous != null) {
                    CURRENT.set(previous);
                } else {
                    CURRENT.remove();
                }
                span.end();
            }
        }
    }
}
