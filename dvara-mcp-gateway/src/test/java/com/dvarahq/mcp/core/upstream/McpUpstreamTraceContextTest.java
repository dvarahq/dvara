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
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.filter.McpRoutingFilter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.AttributeKey;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W3C Trace Context on every call to an upstream MCP server, through the routing filter with a real
 * OpenTelemetry tracer and W3C propagator. Each test runs the call under a caller's server span (continued from a
 * {@code traceparent}, with a {@code tracestate} and caller {@code baggage}) and reads what the server received.
 */
class McpUpstreamTraceContextTest {

    /** The stubs listen on loopback, which calls to registered servers refuse. */
    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();
    private static final Pattern TRACEPARENT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-01");

    private final List<SpanData> ended = new CopyOnWriteArrayList<>();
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

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private final HttpServer[] restServer = new HttpServer[1];
    private final List<Map<String, String>> restSeen = new CopyOnWriteArrayList<>();
    private final McpRoutingFilter routing = new McpRoutingFilter(
            new RestMcpUpstreamConnector(RestClient.builder().requestInterceptor(McpUpstreamTracing.interceptor())
                    .build()),
            connector,
            new RestBridgeUpstreamConnector(RestClient.create(), new OpenApiToolSynthesizer()),
            ObservationRegistry.NOOP);

    private StatelessStubServer upstream;
    private HttpServer sseServer;
    private final List<Path> logs = new ArrayList<>();

    {
        routing.setTracing(new McpUpstreamTracing(tracer, propagator));
    }

    @AfterEach
    void stop() throws IOException {
        connector.evictAll();
        if (upstream != null) {
            upstream.close();
        }
        if (sseServer != null) {
            sseServer.stop(0);
        }
        if (restServer[0] != null) {
            restServer[0].stop(0);
        }
        for (Path log : logs) {
            Files.deleteIfExists(log);
        }
        provider.close();
    }

    private static String newTraceId() {
        byte[] id = new byte[16];
        ThreadLocalRandom.current().nextBytes(id);
        return HexFormat.of().formatHex(id);
    }

    private static String newSpanId() {
        byte[] id = new byte[8];
        ThreadLocalRandom.current().nextBytes(id);
        return HexFormat.of().formatHex(id);
    }

    /** Runs {@code call} under a caller's server span in {@code trace}, with {@code state} and caller baggage. */
    private <T> T underCallerSpan(String trace, TraceState state, Supplier<T> call) {
        Context remote = Context.root().with(io.opentelemetry.api.trace.Span.wrap(SpanContext.createFromRemoteParent(
                trace, newSpanId(), TraceFlags.getSampled(), state)));
        remote = Baggage.builder().put("user", "secret").build().storeInContext(remote);
        io.opentelemetry.api.trace.Span server = otel.spanBuilder("server").setParent(remote).startSpan();
        try (Scope ignored = server.storeInContext(remote).makeCurrent()) {
            return call.get();
        } finally {
            server.end();
        }
    }

    private McpResponse callUnder(String trace, TraceState state, McpRequest request) {
        return underCallerSpan(trace, state, () -> routing.filter(request, r -> null));
    }

    private static McpRequest toolCall(McpServer server, String serverId) {
        return McpRequest.builder().workspaceId("ws-1").serverId(serverId).operation("tools/call").toolName("echo")
                .body(new LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .resolvedServer(server).build();
    }

    private McpServer httpServer() {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream.url()).endpointPath("/mcp").build();
    }

    private SpanData upstreamSpan() {
        List<SpanData> spans = ended.stream().filter(s -> s.getName().equals(McpUpstreamTracing.SPAN_NAME)).toList();
        assertThat(spans).as("one mcp.upstream span per call").hasSize(1);
        return spans.getFirst();
    }

    private static String traceIdOf(String traceparent) {
        Matcher m = TRACEPARENT.matcher(String.valueOf(traceparent));
        assertThat(m.matches()).as("a W3C traceparent: %s", traceparent).isTrue();
        return m.group(1);
    }

    private static String spanIdOf(String traceparent) {
        Matcher m = TRACEPARENT.matcher(traceparent);
        assertThat(m.matches()).isTrue();
        return m.group(2);
    }

    // --- Streamable HTTP --------------------------------------------------------------------------------------------

    /** A handshake revision through the SDK: the header carries the call's own span, in the caller's trace. */
    @Test
    void streamableHttpOnAHandshakeRevision_sendsTheCallsSpanAsTraceparent() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        String trace = newTraceId();

        McpResponse response = callUnder(trace, TraceState.builder().put("vendor", "abc").build(),
                toolCall(httpServer(), "stub"));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        StatelessStubServer.Received call = upstream.last("tools/call");
        SpanData span = upstreamSpan();
        assertThat(call.header("traceparent")).isEqualTo("00-" + trace + "-" + span.getSpanId() + "-01");
        assertThat(call.header("tracestate")).isEqualTo("vendor=abc");
        assertThat(call.header("baggage")).as("baggage is never forwarded").isNull();
        assertThat(call.meta()).as("2025-11-25 defines no trace keys in _meta").doesNotContainKey("traceparent");
        assertThat(span.getKind()).isEqualTo(SpanKind.CLIENT);
        assertThat(span.getTraceId()).isEqualTo(trace);
        assertThat(span.getAttributes().get(AttributeKey.stringKey("mcp.server_id"))).isEqualTo("stub");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("mcp.method"))).isEqualTo("tools/call");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("mcp.transport"))).isEqualTo("STREAMABLE_HTTP");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("mcp.revision"))).isEqualTo("2025-11-25");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("mcp.tool"))).isEqualTo("echo");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("outcome"))).isEqualTo("success");
    }

    /**
     * The SDK session is shared by every caller. Each call sends its own trace, not the one the session was opened in:
     * the header is read for each call, on the calling thread.
     */
    @Test
    void aSharedSessionSendsEachCallsOwnTrace() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        String first = newTraceId();
        String second = newTraceId();

        callUnder(first, TraceState.getDefault(), toolCall(httpServer(), "stub"));
        String atFirst = upstream.last("tools/call").header("traceparent");
        callUnder(second, TraceState.getDefault(), toolCall(httpServer(), "stub"));
        String atSecond = upstream.last("tools/call").header("traceparent");

        assertThat(upstream.count("initialize")).as("one session").isEqualTo(1);
        assertThat(traceIdOf(atFirst)).isEqualTo(first);
        assertThat(traceIdOf(atSecond)).isEqualTo(second);
    }

    /** On 2026-07-28 the call sends the header and the {@code _meta} keys the revision reserves, the same span. */
    @Test
    void streamableHttpOn2026_07_28_sendsTheHeaderAndTheMetaKeys() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        String trace = newTraceId();

        McpResponse response = callUnder(trace, TraceState.builder().put("vendor", "abc").build(),
                toolCall(httpServer(), "stub"));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        StatelessStubServer.Received call = upstream.last("tools/call");
        String header = call.header("traceparent");
        assertThat(traceIdOf(header)).isEqualTo(trace);
        assertThat(spanIdOf(header)).isEqualTo(upstreamSpan().getSpanId());
        assertThat(call.meta()).containsEntry("traceparent", header).containsEntry("tracestate", "vendor=abc")
                .doesNotContainKey("baggage");
        assertThat(call.header("baggage")).isNull();
        assertThat(upstreamSpan().getAttributes().get(AttributeKey.stringKey("mcp.revision"))).isEqualTo("2026-07-28");
    }

    /** A tracestate over the W3C limit is not sent, in the header or in {@code _meta}. */
    @Test
    void aTracestateOverTheW3cLimitIsNotSent() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        TraceState large = TraceState.builder().put("a", "x".repeat(250)).put("b", "y".repeat(250))
                .put("c", "z".repeat(20)).build();
        String trace = newTraceId();

        callUnder(trace, large, toolCall(httpServer(), "stub"));

        StatelessStubServer.Received call = upstream.last("tools/call");
        assertThat(traceIdOf(call.header("traceparent"))).isEqualTo(trace);
        assertThat(call.header("tracestate")).isNull();
        assertThat(call.meta()).containsKey("traceparent").doesNotContainKey("tracestate");
    }

    /** A failed call ends its span with the error code. */
    @Test
    void aFailedCallEndsItsSpanWithTheErrorCode() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.failStatus = 500;

        McpResponse response = callUnder(newTraceId(), TraceState.getDefault(), toolCall(httpServer(), "stub"));

        assertThat(response.getErrorCode()).isNotNull();
        SpanData span = upstreamSpan();
        assertThat(span.getAttributes().get(AttributeKey.stringKey("outcome"))).isEqualTo("error");
        assertThat(span.getAttributes().get(AttributeKey.stringKey("mcp.error_code")))
                .isEqualTo(response.getErrorCode());
    }

    /** With no tracer the call goes out as before: no span, no trace header, no trace key. */
    @Test
    void withNoTracerNothingIsSent() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        routing.setTracing(McpUpstreamTracing.NONE);

        callUnder(newTraceId(), TraceState.getDefault(), toolCall(httpServer(), "stub"));

        StatelessStubServer.Received call = upstream.last("tools/call");
        assertThat(call.header("traceparent")).isNull();
        assertThat(call.meta()).doesNotContainKey("traceparent");
        assertThat(ended).noneMatch(s -> s.getName().equals(McpUpstreamTracing.SPAN_NAME));
        assertThat(new McpUpstreamTracing(io.micrometer.tracing.Tracer.NOOP, propagator)
                .start(toolCall(httpServer(), "stub"), httpServer()).recording()).isFalse();
    }

    /** The context is held only while the call runs: after it, nothing on the thread sends a trace. */
    @Test
    void theContextIsReleasedWhenTheCallEnds() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));

        callUnder(newTraceId(), TraceState.getDefault(), toolCall(httpServer(), "stub"));

        assertThat(McpUpstreamTracing.current()).isEmpty();
    }

    // --- legacy HTTP+SSE ----------------------------------------------------------------------------------------------

    /** The legacy SSE transport sends the header on each message it posts. */
    @Test
    void legacySse_sendsTheTraceparentHeaderOnTheCall() throws Exception {
        List<Map<String, String>> posts = startSseServer();
        McpServer server = McpServer.builder().id("row-sse").serverId("sse").workspaceId("ws-1")
                .transport(McpTransport.SSE).url("http://127.0.0.1:" + sseServer.getAddress().getPort()).build();
        String trace = newTraceId();

        McpResponse response = callUnder(trace, TraceState.getDefault(), toolCall(server, "sse"));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        Map<String, String> call = posts.stream().filter(p -> p.get("body").contains("\"tools/call\""))
                .findFirst().orElseThrow();
        assertThat(call.get("traceparent")).isEqualTo("00-" + trace + "-" + upstreamSpan().getSpanId() + "-01");
        assertThat(call.get("baggage")).isNull();
        assertThat(upstreamSpan().getAttributes().get(AttributeKey.stringKey("mcp.transport"))).isEqualTo("SSE");
    }

    // --- REST ---------------------------------------------------------------------------------------------------------

    /** The REST connector's client: the call's context is written, and the caller's baggage is not. */
    @Test
    void rest_sendsTheCallsTraceparent_andNoBaggage() throws Exception {
        HttpServer rest = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        restServer[0] = rest;
        rest.createContext("/", exchange -> {
            Map<String, String> seen = new LinkedHashMap<>();
            for (String h : List.of("traceparent", "tracestate", "baggage")) {
                String v = exchange.getRequestHeaders().getFirst(h);
                if (v != null) {
                    seen.put(h, v);
                }
            }
            restSeen.add(seen);
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"content\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        rest.start();
        McpServer server = McpServer.builder().id("row-rest").serverId("rest").workspaceId("ws-1")
                .transport(McpTransport.REST).url("http://127.0.0.1:" + rest.getAddress().getPort()).build();
        String trace = newTraceId();

        McpResponse response = callUnder(trace, TraceState.builder().put("vendor", "abc").build(),
                toolCall(server, "rest"));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(restSeen).hasSize(1);
        assertThat(restSeen.getFirst().get("traceparent"))
                .isEqualTo("00-" + trace + "-" + upstreamSpan().getSpanId() + "-01");
        assertThat(restSeen.getFirst()).containsEntry("tracestate", "vendor=abc").doesNotContainKey("baggage");
        assertThat(upstreamSpan().getAttributes().get(AttributeKey.stringKey("mcp.transport"))).isEqualTo("REST");
    }

    /**
     * Spring's instrumented client writes the current context, baggage and all, before the interceptor runs. The
     * interceptor keeps its {@code traceparent}, removes {@code baggage} and an oversized {@code tracestate}.
     */
    @Test
    void theInterceptorRemovesBaggageAndAnOversizedTracestate() throws Exception {
        var request = new MockClientHttpRequest(HttpMethod.POST, URI.create("https://mcp.example/tools/call"));
        request.getHeaders().set("traceparent", "00-" + newTraceId() + "-" + newSpanId() + "-01");
        request.getHeaders().set("tracestate", "a=" + "x".repeat(600));
        request.getHeaders().set("baggage", "user=secret");
        String instrumented = request.getHeaders().getFirst("traceparent");

        McpUpstreamTracing.interceptor().intercept(request, new byte[0], (r, b) -> new MockClientHttpResponse());

        assertThat(request.getHeaders().getFirst("traceparent")).isEqualTo(instrumented);
        assertThat(request.getHeaders().containsHeader("tracestate")).isFalse();
        assertThat(request.getHeaders().containsHeader("baggage")).isFalse();
    }

    // --- STDIO --------------------------------------------------------------------------------------------------------

    private McpServer stdioServer(String mode) throws IOException {
        Path log = Files.createTempFile("stdio-trace-", ".log");
        logs.add(log);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> args = new ArrayList<>(List.of("-cp", System.getProperty("java.class.path"),
                StatelessStdioStub.class.getName(), mode, log.toString()));
        return McpServer.builder().id("row-stdio-" + log.getFileName()).serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command(javaBin).args(args).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> lastToolCallMeta(McpServer server) throws IOException {
        Path log = Path.of(server.getArgs().get(4));
        Map<String, Object> last = null;
        for (String line : Files.readAllLines(log)) {
            if (!line.startsWith("START ")) {
                Map<String, Object> message = JSON.readValue(line, Map.class);
                if ("tools/call".equals(message.get("method"))) {
                    last = message;
                }
            }
        }
        assertThat(last).as("tools/call sent").isNotNull();
        Object meta = ((Map<String, Object>) last.get("params")).get("_meta");
        return meta instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** A STDIO server on 2026-07-28 gets the trace in {@code _meta}, as that revision defines. */
    @Test
    void stdioOn2026_07_28_carriesTheTraceInMeta() throws Exception {
        McpServer server = stdioServer("modern");
        String trace = newTraceId();

        McpResponse response = callUnder(trace, TraceState.getDefault(), toolCall(server, "stdio"));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        Map<String, Object> meta = lastToolCallMeta(server);
        assertThat(meta.get("traceparent")).isEqualTo("00-" + trace + "-" + upstreamSpan().getSpanId() + "-01");
        assertThat(meta).doesNotContainKey("baggage");
        assertThat(upstreamSpan().getAttributes().get(AttributeKey.stringKey("mcp.transport"))).isEqualTo("STDIO");
    }

    /** A STDIO server on a handshake revision gets none: 2025-11-25 and earlier define no place for it. */
    @Test
    void stdioOnAHandshakeRevision_carriesNoTrace_butTheCallHasItsSpan() throws Exception {
        McpServer server = stdioServer("legacy");

        McpResponse response = callUnder(newTraceId(), TraceState.getDefault(), toolCall(server, "stdio"));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(lastToolCallMeta(server)).doesNotContainKey("traceparent");
        assertThat(upstreamSpan().getKind()).isEqualTo(SpanKind.CLIENT);
    }

    // --- the stand-in legacy SSE server -------------------------------------------------------------------------------

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");

    /** A 2024-11-05 server. Returns the POSTs it received, with their trace headers. */
    private List<Map<String, String>> startSseServer() throws IOException {
        List<Map<String, String>> posts = new CopyOnWriteArrayList<>();
        BlockingQueue<String> answers = new LinkedBlockingQueue<>();
        sseServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sseServer.setExecutor(Executors.newCachedThreadPool());
        sseServer.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                stream(exchange, answers);
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> seen = new LinkedHashMap<>();
            seen.put("body", body);
            for (String h : List.of("traceparent", "tracestate", "baggage")) {
                String v = exchange.getRequestHeaders().getFirst(h);
                if (v != null) {
                    seen.put(h, v);
                }
            }
            posts.add(seen);
            Matcher id = ID.matcher(body);
            if (id.find()) {
                String result = body.contains("\"initialize\"")
                        ? "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},"
                                + "\"serverInfo\":{\"name\":\"legacy\",\"version\":\"1\"}}"
                        : body.contains("\"tools/call\"")
                                ? "{\"content\":[{\"type\":\"text\",\"text\":\"pong\"}],\"isError\":false}" : "{}";
                answers.add("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
            }
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        sseServer.start();
        return posts;
    }

    private static void stream(HttpExchange exchange, BlockingQueue<String> answers) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            write(out, "event: endpoint\ndata: /message?sessionId=s1\n\n");
            while (true) {
                String answer = answers.poll(100, TimeUnit.MILLISECONDS);
                write(out, answer != null ? "event: message\ndata: " + answer + "\n\n" : ": keep-alive\n\n");
            }
        } catch (IOException | InterruptedException gatewayLetGo) {
            // the gateway closed the stream
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
