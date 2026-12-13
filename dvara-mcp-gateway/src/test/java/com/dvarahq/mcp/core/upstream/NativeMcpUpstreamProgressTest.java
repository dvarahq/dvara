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

import com.dvarahq.gateway.core.mcp.McpProgressListener;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The native connector asks an upstream server for progress when the caller did, under a token of its own, and
 * passes each notification for that token, and only those, to the call's listener. On every upstream transport the
 * connector speaks: 2026-07-28 Streamable HTTP, a handshake revision over Streamable HTTP, legacy SSE and STDIO.
 *
 * <p>Before the change no token was sent and every notification was dropped, so each test here failed.
 */
class NativeMcpUpstreamProgressTest {

    private static final RegisteredUpstreamEgress LOOPBACK = RegisteredUpstreamEgress.loopbackAllowedForTests();
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    /** One notification as the listener heard it. */
    record Heard(double progress, Double total, String message) {
    }

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private StatelessStubServer upstream;
    private HttpServer legacy;

    @AfterEach
    void stop() {
        connector.evictAll();
        if (upstream != null) {
            upstream.close();
        }
        if (legacy != null) {
            legacy.stop(0);
        }
    }

    // --- 2026-07-28 ----------------------------------------------------------------------------------------------

    /** The server's progress on the request's event stream reaches the listener; another token's does not. */
    @Test
    void aStatelessServersProgressReachesTheCall() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        List<Heard> heard = new CopyOnWriteArrayList<>();

        McpResponse response = connector.forward(toolCall(httpServer(), "a", heard::add));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("modern echo");
        assertThat(heard).containsExactly(new Heard(1, 3.0, "a step 1"), new Heard(2, 3.0, "a step 2"),
                new Heard(3, 3.0, "a step 3"));
        Object sent = upstream.last("tools/call").meta().get("progressToken");
        assertThat(sent).as("the gateway's own token").asString().startsWith("dvara-progress-");
    }

    /** A2 (no token): the server is asked for no progress, and the call is answered as JSON, as before. */
    @Test
    void aCallerThatAskedForNoProgressSendsNoToken() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));

        McpResponse response = connector.forward(toolCall(httpServer(), "a", null));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(upstream.last("tools/call").meta()).doesNotContainKey("progressToken");
    }

    // --- handshake revision over Streamable HTTP (the SDK client) -------------------------------------------------

    @Test
    void aHandshakeServersProgressReachesTheCall() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        List<Heard> heard = new CopyOnWriteArrayList<>();

        McpResponse response = connector.forward(toolCall(httpServer(), "b", heard::add));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("handshake echo");
        assertThat(heard).extracting(Heard::message).containsExactly("b step 1", "b step 2", "b step 3");
        assertThat(String.valueOf(upstream.last("tools/call").meta().get("progressToken")))
                .startsWith("dvara-progress-");
    }

    @Test
    void aHandshakeCallWithoutATokenSendsNone() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));

        connector.forward(toolCall(httpServer(), "b", null));

        assertThat(upstream.last("tools/call").meta()).doesNotContainKey("progressToken");
    }

    /**
     * Two calls in flight at once on the one pooled session: each hears only its own server's progress. The session
     * is shared by every caller, so the token is what tells them apart.
     */
    @Test
    void concurrentCallsOnOneSessionEachHearOnlyTheirOwn() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        upstream.progressGapMs = 150;
        connector.forward(toolCall(httpServer(), "warm", null));   // one pooled session for both calls
        List<Heard> first = new CopyOnWriteArrayList<>();
        List<Heard> second = new CopyOnWriteArrayList<>();

        CompletableFuture<McpResponse> a = CompletableFuture.supplyAsync(
                () -> connector.forward(toolCall(httpServer(), "first", first::add)));
        CompletableFuture<McpResponse> b = CompletableFuture.supplyAsync(
                () -> connector.forward(toolCall(httpServer(), "second", second::add)));

        assertThat(a.get(10, TimeUnit.SECONDS).getHttpStatus()).isEqualTo(200);
        assertThat(b.get(10, TimeUnit.SECONDS).getHttpStatus()).isEqualTo(200);
        assertThat(first).extracting(Heard::message)
                .containsExactly("first step 1", "first step 2", "first step 3");
        assertThat(second).extracting(Heard::message)
                .containsExactly("second step 1", "second step 2", "second step 3");
        assertThat(upstream.received.stream().filter(r -> "tools/call".equals(r.method()))
                .map(r -> r.meta().get("progressToken")).filter(java.util.Objects::nonNull).distinct().count())
                .as("a token of its own for each call").isEqualTo(2);
    }

    // --- STDIO ---------------------------------------------------------------------------------------------------

    @Test
    void aStdioServersProgressReachesTheCall() {
        String javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
        McpServer server = McpServer.builder().id("row-stdio").serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command(javaBin)
                .args(List.of("-cp", System.getProperty("java.class.path"), ProgressStdioStub.class.getName()))
                .build();
        List<Heard> heard = new CopyOnWriteArrayList<>();

        McpResponse response = connector.forward(toolCall(server, "c", heard::add));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("stdio c");
        assertThat(heard).extracting(Heard::message).containsExactly("c step 1", "c step 2", "c step 3");
    }

    // --- legacy SSE (2024-11-05) ---------------------------------------------------------------------------------

    @Test
    void aLegacySseServersProgressReachesTheCall() throws Exception {
        startLegacy();
        McpServer server = McpServer.builder().id("row-sse").serverId("legacy").workspaceId("ws-1")
                .transport(McpTransport.SSE).url("http://127.0.0.1:" + legacy.getAddress().getPort()).build();
        List<Heard> heard = new CopyOnWriteArrayList<>();

        McpResponse response = connector.forward(toolCall(server, "d", heard::add));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("pong d");
        assertThat(heard).extracting(Heard::message).containsExactly("d step 1", "d step 2", "d step 3");
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private McpServer httpServer() {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream.url()).endpointPath("/mcp").build();
    }

    private static McpRequest toolCall(McpServer server, String tag, java.util.function.Consumer<Heard> heard) {
        McpProgressListener listener = heard == null ? null
                : (progress, total, message) -> heard.accept(new Heard(progress, total, message));
        return McpRequest.builder().workspaceId("ws-1").serverId(server.getServerId()).operation("tools/call")
                .toolName("echo").body(new java.util.LinkedHashMap<>(Map.of("name", "echo",
                        "arguments", Map.of("tag", tag))))
                .resolvedServer(server).progressListener(listener).build();
    }

    /**
     * A 2024-11-05 server: {@code GET} opens the event stream and names the message endpoint; each {@code POST} is
     * accepted with 202 and answered on the stream, a tool call that sent a token with progress first.
     */
    @SuppressWarnings("unchecked")
    private void startLegacy() throws IOException {
        BlockingQueue<String> events = new LinkedBlockingQueue<>();
        legacy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        legacy.setExecutor(Executors.newCachedThreadPool());
        legacy.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                stream(exchange, events);
                return;
            }
            Map<String, Object> body = JSON.readValue(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Map.class);
            Object id = body.get("id");
            Map<String, Object> params = body.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
            if (id != null) {
                Object result = switch (String.valueOf(body.get("method"))) {
                    case "initialize" -> Map.of("protocolVersion", "2024-11-05",
                            "capabilities", Map.of("tools", Map.of()),
                            "serverInfo", Map.of("name", "legacy", "version", "1"));
                    case "tools/call" -> {
                        Object token = params.get("_meta") instanceof Map<?, ?> m ? m.get("progressToken") : null;
                        Object tag = params.get("arguments") instanceof Map<?, ?> a ? a.get("tag") : null;
                        if (token != null) {
                            events.add(JSON.writeValueAsString(Map.of("jsonrpc", "2.0",
                                    "method", "notifications/progress", "params",
                                    Map.of("progressToken", "not-yours", "progress", 99))));
                            for (int i = 1; i <= 3; i++) {
                                events.add(JSON.writeValueAsString(Map.of("jsonrpc", "2.0",
                                        "method", "notifications/progress", "params", Map.of("progressToken", token,
                                                "progress", i, "message", tag + " step " + i))));
                            }
                        }
                        yield Map.of("content", List.of(Map.of("type", "text", "text", "pong " + tag)));
                    }
                    default -> Map.of();
                };
                events.add(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result", result)));
            }
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        legacy.start();
    }

    private static void stream(HttpExchange exchange, BlockingQueue<String> events) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            write(out, "event: endpoint\ndata: /message?sessionId=s1\n\n");
            while (true) {
                String event = events.poll(100, TimeUnit.MILLISECONDS);
                write(out, event != null ? "event: message\ndata: " + event + "\n\n" : ": keep-alive\n\n");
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
