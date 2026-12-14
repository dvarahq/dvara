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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.api.common.AttributeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The span of a hop and the trace headers sent with it, on a real OpenTelemetry tracer and W3C propagator.
 */
class A2aHopTracingTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT = "00f067aa0ba902b7";

    private final List<SpanData> ended = new ArrayList<>();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
                @Override
                public CompletableResultCode export(Collection<SpanData> spans) {
                    ended.addAll(spans);
                    return CompletableResultCode.ofSuccess();
                }

                @Override
                public CompletableResultCode flush() {
                    return CompletableResultCode.ofSuccess();
                }

                @Override
                public CompletableResultCode shutdown() {
                    return CompletableResultCode.ofSuccess();
                }
            }))
            .build();
    private final io.opentelemetry.api.trace.Tracer otel = provider.get("test");
    private final OtelTracer tracer = new OtelTracer(otel, new OtelCurrentTraceContext(), event -> { });
    private final OtelPropagator propagator = new OtelPropagator(ContextPropagators.create(TextMapPropagator.composite(
            W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance())), otel);
    private final A2aHopTracing tracing = new A2aHopTracing(tracer, propagator);

    @AfterEach
    void close() {
        provider.close();
    }

    private static A2aRequest request() {
        return A2aRequest.builder().targetAgentId("agent-b").operation("message/send").sessionId("s-1")
                .resolvedAgent(A2aAgent.builder().agentId("agent-b").build()).build();
    }

    /** Runs {@code body} under a caller's span, continued from {@code tracestate}, with caller baggage. */
    private Map<String, String> underCallerSpan(TraceState state, java.util.function.Function<A2aHopTracing.Hop, Void> body) {
        Map<String, String> headers = new LinkedHashMap<>();
        Context remote = Context.root().with(io.opentelemetry.api.trace.Span.wrap(SpanContext.createFromRemoteParent(
                TRACE, PARENT, TraceFlags.getSampled(), state)));
        remote = Baggage.builder().put("user", "secret").build().storeInContext(remote);
        io.opentelemetry.api.trace.Span server = otel.spanBuilder("server").setParent(remote).startSpan();
        try (Scope ignored = server.storeInContext(remote).makeCurrent()) {
            A2aHopTracing.Hop hop = tracing.start(request(), "message/send");
            hop.inject(headers::put);
            body.apply(hop);
        } finally {
            server.end();
        }
        return headers;
    }

    @Test
    void aHopIsAClientSpanInTheCallersTrace_andItsContextIsSentAsTraceparent() {
        Map<String, String> headers = underCallerSpan(TraceState.builder().put("vendor", "abc").build(), hop -> {
            hop.end(200, null);
            hop.end(500, "A2A_UPSTREAM_ERROR");   // a second end does nothing
            return null;
        });

        SpanData hop = ended.stream().filter(s -> s.getName().equals(A2aHopTracing.SPAN_NAME)).findFirst().orElseThrow();
        assertThat(hop.getKind()).isEqualTo(SpanKind.CLIENT);
        assertThat(hop.getTraceId()).isEqualTo(TRACE);
        assertThat(headers.get("traceparent")).isEqualTo("00-" + TRACE + "-" + hop.getSpanId() + "-01");
        assertThat(headers.get("tracestate")).isEqualTo("vendor=abc");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("a2a.peer_agent"))).isEqualTo("agent-b");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("a2a.method"))).isEqualTo("message/send");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("a2a.session_id"))).isEqualTo("s-1");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("outcome"))).isEqualTo("success");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("a2a.error_code"))).isNull();
        assertThat(ended).filteredOn(s -> s.getName().equals(A2aHopTracing.SPAN_NAME)).hasSize(1);
    }

    @Test
    void baggageIsNeverSentToAPeer() {
        Map<String, String> headers = underCallerSpan(TraceState.getDefault(), hop -> null);

        assertThat(headers).containsOnlyKeys("traceparent");
    }

    @Test
    void aTracestateOverTheW3cLimitIsNotSent() {
        TraceState large = TraceState.builder().put("a", "x".repeat(250)).put("b", "y".repeat(250))
                .put("c", "z".repeat(20)).build();

        Map<String, String> headers = underCallerSpan(large, hop -> null);

        assertThat(headers).containsKey("traceparent").doesNotContainKey("tracestate");
    }

    @Test
    void aFailedHopEndsWithItsErrorCode() {
        underCallerSpan(TraceState.getDefault(), hop -> {
            hop.end(502, "A2A_UPSTREAM_UNREACHABLE");
            return null;
        });

        SpanData hop = ended.stream().filter(s -> s.getName().equals(A2aHopTracing.SPAN_NAME)).findFirst().orElseThrow();
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("outcome"))).isEqualTo("error");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("a2a.error_code"))).isEqualTo("A2A_UPSTREAM_UNREACHABLE");
        assertThat(hop.getAttributes().get(AttributeKey.stringKey("http.response.status_code"))).isEqualTo("502");
    }

    @Test
    void theInterceptorSendsTheCurrentContext_andNothingWithoutOne() throws Exception {
        var withNoSpan = new MockClientHttpRequest(HttpMethod.GET, URI.create("https://peer.example/card"));
        tracing.interceptor().intercept(withNoSpan, new byte[0], (r, b) -> new MockClientHttpResponse());
        assertThat(withNoSpan.getHeaders().containsHeader("traceparent")).isFalse();

        var withSpan = new MockClientHttpRequest(HttpMethod.GET, URI.create("https://peer.example/card"));
        underCallerSpan(TraceState.getDefault(), hop -> {
            try {
                tracing.interceptor().intercept(withSpan, new byte[0], (r, b) -> new MockClientHttpResponse());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            return null;
        });
        assertThat(withSpan.getHeaders().getFirst("traceparent")).startsWith("00-" + TRACE + "-");
        assertThat(withSpan.getHeaders().containsHeader("baggage")).isFalse();
    }

    @Test
    void theTaskIdIsATaskCallsId_orTheMessagesTaskId() {
        assertThat(A2aHopTracing.taskId(A2aRequest.builder().operation("tasks/get")
                .params(Map.of("id", "t-1")).build())).isEqualTo("t-1");
        assertThat(A2aHopTracing.taskId(A2aRequest.builder().operation("message/send")
                .params(Map.of("message", Map.of("taskId", "t-2"))).build())).isEqualTo("t-2");
        assertThat(A2aHopTracing.taskId(A2aRequest.builder().operation("message/send")
                .params(Map.of("message", Map.of())).build())).isNull();
    }

    @Test
    void withNoTracerAHopHasNoSpanAndSendsNothing() {
        A2aHopTracing.Hop hop = A2aHopTracing.NONE.start(request(), "message/send");
        Map<String, String> headers = new LinkedHashMap<>();

        hop.inject(headers::put);
        hop.end(200, null);

        assertThat(hop.recording()).isFalse();
        assertThat(headers).isEmpty();
        assertThat(new A2aHopTracing(io.micrometer.tracing.Tracer.NOOP, propagator).start(request(), "x").recording())
                .isFalse();
    }
}
