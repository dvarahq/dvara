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
import com.dvarahq.gateway.core.net.ResponseLimitResolver;
import com.dvarahq.gateway.core.net.ResponseLimits;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A tool result from an upstream MCP server is bounded before it is parsed. Each test runs against a real
 * HTTP server that answers with more than the MCP plane's default limit of 4 MiB, on every transport the gateway
 * reaches over HTTP: REST, REST_BRIDGE and native Streamable HTTP. The call is refused with
 * {@code MCP_RESPONSE_TOO_LARGE} and the upstream is asked once, not again.
 */
class McpResponseSizeLimitTest {

    /** The test servers listen on loopback, which calls to registered servers refuse. */
    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();

    /** One byte over the plane's default whole-answer limit, 4 MiB. */
    private static final int OVER_DEFAULT = 4 * 1024 * 1024 + 1;

    private HttpServer server;
    private final AtomicInteger toolCalls = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    // --- REST ------------------------------------------------------------------------------------------------------

    @Test
    void aRestToolResultOverTheLimitIsRefusedAndNotRetried() throws Exception {
        start(exchange -> {
            toolCalls.incrementAndGet();
            sendJson(exchange, "{\"content\":[{\"type\":\"text\",\"text\":\"" + "x".repeat(OVER_DEFAULT) + "\"}]}",
                    false);
        });

        McpResponse response = new RestMcpUpstreamConnector(RestClient.create()).forward(call(McpTransport.REST));

        assertRefused(response);
        assertThat(toolCalls).hasValue(1);
    }

    @Test
    void aRestToolResultWithAStatedLengthOverTheLimitIsRefused() throws Exception {
        start(exchange -> {
            toolCalls.incrementAndGet();
            sendJson(exchange, "{\"content\":[{\"type\":\"text\",\"text\":\"" + "x".repeat(OVER_DEFAULT) + "\"}]}",
                    true);
        });

        McpResponse response = new RestMcpUpstreamConnector(RestClient.create()).forward(call(McpTransport.REST));

        assertRefused(response);
    }

    // --- REST_BRIDGE -----------------------------------------------------------------------------------------------

    @Test
    void aRestBridgeAnswerOverTheLimitIsRefused() throws Exception {
        start(exchange -> {
            toolCalls.incrementAndGet();
            sendJson(exchange, "\"" + "x".repeat(OVER_DEFAULT) + "\"", false);
        });
        McpServer bridge = McpServer.builder().serverId("bridge").workspaceId("ws-1")
                .transport(McpTransport.REST_BRIDGE).url(baseUrl())
                .openApiSpec("""
                        openapi: 3.0.0
                        info: { title: Big, version: 1.0.0 }
                        paths:
                          /tools/call:
                            get:
                              operationId: fetchBig
                        """)
                .build();
        McpRequest request = McpRequest.builder().workspaceId("ws-1").serverId("bridge")
                .operation("tools/call").toolName("fetchBig").body(Map.of("name", "fetchBig", "arguments", Map.of()))
                .resolvedServer(bridge).build();

        McpResponse response = new RestBridgeUpstreamConnector(RestClient.create(), new OpenApiToolSynthesizer())
                .forward(request);

        assertRefused(response);
        assertThat(toolCalls).hasValue(1);
    }

    // --- native Streamable HTTP ------------------------------------------------------------------------------------

    @Test
    void aNativeToolResultOverTheLimitIsRefused() throws Exception {
        startNative((exchange, id) -> sendJson(exchange, toolResult(id, "x".repeat(OVER_DEFAULT)), false));
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
        try {
            McpResponse response = connector.forward(call(McpTransport.STREAMABLE_HTTP));

            assertRefused(response);
            assertThat(toolCalls).hasValue(1);
        } finally {
            connector.evictAll();
        }
    }

    @Test
    void aNativeToolResultStreamedAsOneEventOverTheLimitIsRefused() throws Exception {
        startNative((exchange, id) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("event: message\ndata: " + toolResult(id, "x".repeat(OVER_DEFAULT)) + "\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
        try {
            McpResponse response = connector.forward(call(McpTransport.STREAMABLE_HTTP));

            assertRefused(response);
        } finally {
            connector.evictAll();
        }
    }

    @Test
    void aNativeToolResultUnderTheLimitIsServed() throws Exception {
        startNative((exchange, id) -> sendJson(exchange, toolResult(id, "fine"), false));
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
        try {
            McpResponse response = connector.forward(call(McpTransport.STREAMABLE_HTTP));

            assertThat(response.getHttpStatus()).isEqualTo(200);
            assertThat(response.getErrorCode()).isNull();
        } finally {
            connector.evictAll();
        }
    }

    // --- configured limits -----------------------------------------------------------------------------------------

    /** A workspace's own limit replaces the fleet one for its calls, and only for its calls. */
    @Test
    void aWorkspaceLimitAppliesToThatWorkspacesCallsOnly() throws Exception {
        start(exchange -> sendJson(exchange,
                "{\"content\":[{\"type\":\"text\",\"text\":\"" + "x".repeat(4096) + "\"}]}", false));
        WorkspaceRepository workspaces = org.mockito.Mockito.mock(WorkspaceRepository.class);
        org.mockito.Mockito.when(workspaces.findById("ws-1")).thenReturn(java.util.Optional.of(Workspace.builder()
                .id("ws-1").metadata(Map.of("mcp.response-limits.max-body-bytes", "1024")).build()));
        RestMcpUpstreamConnector connector = new RestMcpUpstreamConnector(RestClient.create(),
                new ResponseLimitResolver(ResponseLimits.MCP_DEFAULTS, workspaces, ResponseLimits.MCP_KEY_PREFIX));

        assertRefused(connector.forward(call(McpTransport.REST)));
        McpRequest other = call(McpTransport.REST);
        other.setWorkspaceId("ws-2");
        assertThat(connector.forward(other).getHttpStatus()).isEqualTo(200);
    }

    /** The refusal is the gateway's decision, recorded on the call as a DENY. */
    @Test
    void theRoutingFilterRecordsARefusedAnswerAsADeny() throws Exception {
        start(exchange -> sendJson(exchange, "{\"content\":\"" + "x".repeat(4096) + "\"}", false));
        ResponseLimitResolver small = ResponseLimitResolver.fleetOnly(new ResponseLimits(1024, 4096));
        com.dvarahq.mcp.core.filter.McpRoutingFilter filter = new com.dvarahq.mcp.core.filter.McpRoutingFilter(
                new RestMcpUpstreamConnector(RestClient.create(), small), new NativeMcpUpstreamConnector(small, LOOPBACK),
                new RestBridgeUpstreamConnector(RestClient.create(), new OpenApiToolSynthesizer(), small),
                io.micrometer.observation.ObservationRegistry.NOOP);
        McpRequest request = call(McpTransport.REST);
        request.setPolicyDecision("ALLOW");

        assertRefused(filter.filter(request, null));
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");
    }

    /**
     * An SSE answer whose first event (a progress notification) was delivered, then a result over the per-event
     * limit: the SDK cannot pass that failure to the call, so the session is ended and the call is told why, at once
     * rather than at the SDK's 30-second request timeout.
     */
    @Test
    void aNativeResultRefusedAfterAnEarlierEventStillReachesTheCallAtOnce() throws Exception {
        startNative((exchange, id) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\","
                        + "\"params\":{\"progressToken\":\"t\",\"progress\":1}}\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.write(("event: message\ndata: " + toolResult(id, "x".repeat(8192)) + "\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            } catch (IOException gatewayStoppedReading) {
                // expected
            }
        });
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(
                ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)), LOOPBACK);
        try {
            long started = System.nanoTime();
            McpResponse response = connector.forward(call(McpTransport.STREAMABLE_HTTP));

            assertRefused(response);
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(
                    java.time.Duration.ofSeconds(15));
        } finally {
            connector.evictAll();
        }
    }

    /** A native server's JSON answer under a limit it would pass by default is refused under the workspace limit. */
    @Test
    void aChangedWorkspaceLimitReachesAPooledNativeSession() throws Exception {
        startNative((exchange, id) -> sendJson(exchange, toolResult(id, "x".repeat(4096)), false));
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> metadata =
                new java.util.concurrent.atomic.AtomicReference<>(Map.of());
        WorkspaceRepository workspaces = org.mockito.Mockito.mock(WorkspaceRepository.class);
        org.mockito.Mockito.when(workspaces.findById("ws-1")).thenAnswer(invocation -> java.util.Optional.of(
                Workspace.builder().id("ws-1").metadata(metadata.get()).build()));
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(
                new ResponseLimitResolver(ResponseLimits.MCP_DEFAULTS, workspaces, ResponseLimits.MCP_KEY_PREFIX), LOOPBACK);
        try {
            assertThat(connector.forward(call(McpTransport.STREAMABLE_HTTP)).getHttpStatus()).isEqualTo(200);

            metadata.set(Map.of("mcp.response-limits.max-body-bytes", 1024));

            assertRefused(connector.forward(call(McpTransport.STREAMABLE_HTTP)));
        } finally {
            connector.evictAll();
        }
    }

    // --- native STDIO ---------------------------------------------------------------------------------------

    /**
     * A STDIO server's message is held to {@code max-body-bytes} too, and refused as soon as it passes
     * it, as an HTTP answer is. SDK 2.0.1's STDIO transport stopped reading at the limit but left the call waiting
     * for its 30-second request timeout, then answered {@code mcp_server_unavailable}, and the server ran until then.
     * The stub server never exits by itself: it is blocked writing the rest of its answer.
     */
    @Test
    void aStdioToolResultOverTheLimitIsRefusedAtOnce() throws Exception {
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(
                ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)), LOOPBACK);
        try {
            long started = System.nanoTime();
            McpResponse response = connector.forward(stdioCall(1_000_000));

            assertRefused(response);
            assertThat(String.valueOf(response.getErrorMessage())).contains("4096 bytes");
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(
                    java.time.Duration.ofSeconds(10));
            // The server process and the transport's reader threads are gone, before any clean-up by the test.
            awaitGone(() -> stdioServers().isEmpty(), "STDIO server process");
            awaitGone(() -> stdioThreads().isEmpty(), "STDIO reader threads");
        } finally {
            connector.evictAll();
        }
    }

    /** The refused session is dropped, so the next call starts the server again and is served. */
    @Test
    void aStdioCallAfterARefusalStartsANewSessionAndIsServed() throws Exception {
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(
                ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)), LOOPBACK);
        try {
            McpRequest big = stdioCall(1_000_000);
            assertRefused(connector.forward(big));

            McpRequest small = stdioCall(1_000_000);
            small.setResolvedServer(big.getResolvedServer());
            small.setBody(Map.of("name", "big", "arguments", Map.of("size", 100)));
            McpResponse response = connector.forward(small);

            assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
            assertThat(response.getErrorCode()).isNull();
        } finally {
            connector.evictAll();
        }
    }

    @Test
    void aStdioToolResultUnderTheLimitIsServed() throws Exception {
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(
                ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)), LOOPBACK);
        try {
            McpResponse response = connector.forward(stdioCall(100));

            assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
            assertThat(response.getErrorCode()).isNull();
        } finally {
            connector.evictAll();
        }
    }

    /** The limit the SDK transports take is {@code max-body-bytes}; off or too large for an int is no limit. */
    @Test
    void theSdkMessageLimitIsTheBodyLimit() {
        assertThat(NativeMcpUpstreamConnector.sdkMessageLimit(ResponseLimits.MCP_DEFAULTS)).isEqualTo(4 * 1024 * 1024);
        assertThat(NativeMcpUpstreamConnector.sdkMessageLimit(new ResponseLimits(0, 0))).isEqualTo(Integer.MAX_VALUE);
        assertThat(NativeMcpUpstreamConnector.sdkMessageLimit(new ResponseLimits(1L << 40, 0)))
                .isEqualTo(Integer.MAX_VALUE);
    }

    /** A tools/call to a STDIO server that answers it with a text of {@code resultChars} characters. */
    private static McpRequest stdioCall(int resultChars) throws IOException {
        java.nio.file.Path source = java.nio.file.Files.createTempFile("stdio-mcp-", ".java");
        source.toFile().deleteOnExit();
        java.nio.file.Files.writeString(source, STDIO_SERVER);
        String javaCommand = ProcessHandle.current().info().command().orElse("java");
        McpServer upstream = McpServer.builder().id("row-stdio-" + resultChars).serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command(javaCommand)
                .args(java.util.List.of(source.toString(), String.valueOf(resultChars))).build();
        upstream.setPins(StdioFingerprints.refresh(upstream));   // What the gateway's first sync pins
        return McpRequest.builder().workspaceId("ws-1").serverId("stdio").operation("tools/call")
                .toolName("big").body(Map.of("name", "big", "arguments", Map.of()))
                .resolvedServer(upstream).build();
    }

    /** The stub STDIO servers this JVM started that are still running. */
    private static java.util.List<ProcessHandle> stdioServers() {
        return ProcessHandle.current().descendants().filter(ProcessHandle::isAlive)
                .filter(p -> p.info().commandLine().orElse("").contains("stdio-mcp-")).toList();
    }

    /** The STDIO transport's reader threads still alive. */
    private static java.util.List<String> stdioThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive).map(Thread::getName)
                .filter(name -> name.startsWith("mcp-stdio-")).toList();
    }

    private static void awaitGone(java.util.function.BooleanSupplier gone, String what) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!gone.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(gone.getAsBoolean()).as(what + " still running after a refusal").isTrue();
    }

    /** A minimal MCP server on STDIO, run as a Java source file: it answers initialize, and tools/call with N x's. */
    private static final String STDIO_SERVER = """
            import java.io.*;
            import java.util.regex.*;
            public class StdioMcp {
                public static void main(String[] args) throws Exception {
                    int size = Integer.parseInt(args[0]);
                    BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
                    PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
                    Pattern id = Pattern.compile("\\"id\\"\\\\s*:\\\\s*(\\\\d+|\\"[^\\"]*\\")");
                    String line;
                    while ((line = in.readLine()) != null) {
                        Matcher m = id.matcher(line);
                        if (!m.find()) { continue; }
                        String rid = m.group(1);
                        if (line.contains("\\"initialize\\"")) {
                            out.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":" + rid + ",\\"result\\":{"
                                    + "\\"protocolVersion\\":\\"2025-06-18\\",\\"capabilities\\":{\\"tools\\":{}},"
                                    + "\\"serverInfo\\":{\\"name\\":\\"stdio\\",\\"version\\":\\"1\\"}}}");
                        } else if (line.contains("\\"tools/call\\"")) {
                            Matcher asked = Pattern.compile("\\"size\\"\\\\s*:\\\\s*(\\\\d+)").matcher(line);
                            int n = asked.find() ? Integer.parseInt(asked.group(1)) : size;
                            out.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":" + rid + ",\\"result\\":{\\"content\\":"
                                    + "[{\\"type\\":\\"text\\",\\"text\\":\\"" + "x".repeat(n) + "\\"}]}}");
                        } else {
                            out.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":" + rid + ",\\"result\\":{}}");
                        }
                    }
                }
            }
            """;

    // --- helpers ---------------------------------------------------------------------------------------------------

    static void assertRefused(McpResponse response) {
        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("MCP_RESPONSE_TOO_LARGE");
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error).containsEntry("code", "mcp_response_too_large");
    }

    private McpRequest call(McpTransport transport) {
        McpServer upstream = McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(transport).url(baseUrl()).endpointPath("/mcp").build();
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tools/call")
                .toolName("big").body(Map.of("name", "big", "arguments", Map.of()))
                .resolvedServer(upstream).build();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    interface ToolCallAnswer {
        void answer(HttpExchange exchange, String id) throws IOException;
    }

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");
    private static final Pattern VERSION = Pattern.compile("\"protocolVersion\"\\s*:\\s*\"([^\"]+)\"");

    /** A Streamable HTTP MCP server with one tool, answered by {@code toolCall}. */
    private void startNative(ToolCallAnswer toolCall) throws IOException {
        start(exchange -> {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders("DELETE".equals(exchange.getRequestMethod()) ? 200 : 405, -1);
                exchange.close();
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher id = ID.matcher(body);
            if (!id.find()) {
                exchange.sendResponseHeaders(202, -1);   // a notification
                exchange.close();
                return;
            }
            if (body.contains("\"initialize\"")) {
                Matcher version = VERSION.matcher(body);
                String protocol = version.find() ? version.group(1) : "2025-06-18";
                exchange.getResponseHeaders().add("Mcp-Session-Id", "session-1");
                sendJson(exchange, "{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":{\"protocolVersion\":\""
                        + protocol + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"stub\","
                        + "\"version\":\"1\"}}}", true);
                return;
            }
            if (body.contains("\"tools/call\"")) {
                toolCalls.incrementAndGet();
                toolCall.answer(exchange, id.group(1));
                return;
            }
            sendJson(exchange, "{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":{}}", true);
        });
    }

    private static String toolResult(String id, String text) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\""
                + text + "\"}],\"isError\":false}}";
    }

    /** Sends a JSON body, with its length stated or chunked. A client that stops reading ends the write early. */
    static void sendJson(HttpExchange exchange, String json, boolean statedLength) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, statedLength ? bytes.length : 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } catch (IOException clientStoppedReading) {
            // expected once the gateway refuses the answer
        }
    }
}
