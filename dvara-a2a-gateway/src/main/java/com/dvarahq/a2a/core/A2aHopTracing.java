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
package com.dvarahq.a2a.core;

import com.dvarahq.gateway.core.a2a.A2aRequest;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.http.client.ClientHttpRequestInterceptor;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * W3C Trace Context on every A2A hop, so a chain of agents through the gateway is one trace.
 *
 * <p>The incoming {@code traceparent} is continued by the server span Spring opens for the request. This class does
 * the outbound half: a span for each hop to a peer, a child of that request's span, whose context is sent to the peer
 * as {@code traceparent} and {@code tracestate}. The peer's own spans then join the caller's trace, and a peer that
 * calls the gateway again with that header puts the next hop in the same trace.
 *
 * <p>Only those two headers are sent. {@code baggage} is never forwarded: it is free text from the caller, and a peer
 * is a different party. A {@code tracestate} longer than {@value #MAX_TRACESTATE} characters (the W3C limit) is not
 * sent. Neither header is read for any decision; they are carried, nothing more.
 *
 * <p>Span tags. Low cardinality: {@code a2a.peer_agent}, {@code a2a.method} (the version-neutral operation, such as
 * {@code message/send}), {@code a2a.binding}, {@code a2a.version}, {@code outcome}, {@code a2a.error_code}. On the
 * span only: {@code a2a.session_id}, {@code a2a.skill}, {@code a2a.task_id} and {@code http.response.status_code}.
 * Spans made here through the {@link Tracer} create no metric, so none of these becomes a metric label (the Q3-08-9
 * lesson).
 *
 * <p>With no tracer (tracing not on the classpath) every method does nothing, and a hop goes out as before.
 */
public final class A2aHopTracing {

    /** The span name of a hop. */
    public static final String SPAN_NAME = "a2a.hop";
    /** The W3C limit on {@code tracestate}: 512 characters. A longer one is not forwarded. */
    public static final int MAX_TRACESTATE = 512;

    static final String TRACEPARENT = "traceparent";
    static final String TRACESTATE = "tracestate";
    private static final List<String> FORWARDED = List.of(TRACEPARENT, TRACESTATE);

    /** No tracing: hops are sent without trace headers and make no span. */
    public static final A2aHopTracing NONE = new A2aHopTracing(null, null);

    private final Tracer tracer;
    private final Propagator propagator;

    public A2aHopTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer == null || tracer == Tracer.NOOP ? null : tracer;
        this.propagator = propagator;
    }

    public static A2aHopTracing orNone(A2aHopTracing tracing) {
        return tracing != null ? tracing : NONE;
    }

    /** Starts the span of a hop to {@code request}'s resolved agent, as a child of the current span. Never null. */
    public Hop start(A2aRequest request, String fallbackOperation) {
        if (tracer == null) {
            return Hop.NONE;
        }
        // A child of the current span: the request's, or the stream thread's, which carries it (see wrap).
        Span.Builder span = tracer.spanBuilder().name(SPAN_NAME).kind(Span.Kind.CLIENT);
        var agent = request.getResolvedAgent();
        tag(span, "a2a.peer_agent", agent != null ? agent.getAgentId() : request.getTargetAgentId());
        tag(span, "a2a.method", request.getOperation() != null ? request.getOperation() : fallbackOperation);
        tag(span, "a2a.binding", A2aProtocolVersions.recordedPeerBinding(agent));
        tag(span, "a2a.version", A2aProtocolVersions.recordedPeerVersion(agent));
        tag(span, "a2a.session_id", request.getSessionId());
        tag(span, "a2a.skill", request.getSkill());
        tag(span, "a2a.task_id", taskId(request));
        return new Hop(span.start(), propagator);
    }

    /** The task a hop names: a task call's {@code id}, or the message's {@code taskId}; null when it names none. */
    static String taskId(A2aRequest request) {
        Map<String, Object> params = request.getParams();
        if (params == null) {
            return null;
        }
        if (request.getOperation() != null && request.getOperation().startsWith("tasks/")) {
            return params.get("id") instanceof String id ? id : null;
        }
        return params.get("message") instanceof Map<?, ?> message && message.get("taskId") instanceof String id
                ? id : null;
    }

    /**
     * Runs {@code task} in the trace context current now, on whatever thread runs it. A stream is read on a thread of
     * its own; without this its hop would start a trace of its own.
     */
    public Runnable wrap(Runnable task) {
        return tracer == null ? task : tracer.currentTraceContext().wrap(task);
    }

    /**
     * Sends the current trace context with each request of a client: the gateway's calls that are not a hop of their
     * own, such as an Agent Card fetch and a push notification delivered to the caller's webhook. Nothing is sent when
     * there is no current span.
     */
    public ClientHttpRequestInterceptor interceptor() {
        return (request, body, execution) -> {
            if (tracer != null && propagator != null) {
                Span current = tracer.currentSpan();
                if (current != null) {
                    inject(propagator, current.context(), (k, v) -> request.getHeaders().set(k, v));
                }
            }
            return execution.execute(request, body);
        };
    }

    /** Writes {@code context} as {@code traceparent} and {@code tracestate} only, the latter within its limit. */
    static void inject(Propagator propagator, TraceContext context, BiConsumer<String, String> header) {
        propagator.inject(context, header, (carrier, key, value) -> {
            if (key == null || value == null || !FORWARDED.contains(key.toLowerCase(java.util.Locale.ROOT))) {
                return;
            }
            if (TRACESTATE.equalsIgnoreCase(key) && (value.isEmpty() || value.length() > MAX_TRACESTATE)) {
                return;
            }
            carrier.accept(key.toLowerCase(java.util.Locale.ROOT), value);
        });
    }

    private static void tag(Span.Builder span, String key, String value) {
        if (value != null && !value.isBlank()) {
            span.tag(key, value);
        }
    }

    /** The span of one hop. Ended once; later calls do nothing. */
    public static final class Hop {

        static final Hop NONE = new Hop(null, null);

        private final Span span;
        private final Propagator propagator;
        private boolean ended;

        private Hop(Span span, Propagator propagator) {
            this.span = span;
            this.propagator = propagator;
        }

        /** True when this hop has a span (tracing is on). */
        public boolean recording() {
            return span != null;
        }

        /** Writes this hop's context into the outbound request's headers. */
        public void inject(BiConsumer<String, String> header) {
            if (span != null && propagator != null) {
                A2aHopTracing.inject(propagator, span.context(), header);
            }
        }

        /** Ends the span with the hop's outcome: {@code errorCode} null is a success. */
        public synchronized void end(int httpStatus, String errorCode) {
            if (span == null || ended) {
                return;
            }
            ended = true;
            if (httpStatus > 0) {
                span.tag("http.response.status_code", String.valueOf(httpStatus));
            }
            span.tag("outcome", errorCode == null ? "success" : "error");
            if (errorCode != null) {
                span.tag("a2a.error_code", errorCode);
            }
            span.end();
        }
    }
}
