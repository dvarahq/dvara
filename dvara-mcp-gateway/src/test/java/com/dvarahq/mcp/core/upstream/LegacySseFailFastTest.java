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
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.gateway.core.net.ResponseLimitResolver;
import com.dvarahq.gateway.core.net.ResponseLimits;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A call to a server on the legacy SSE transport (2024-11-05) whose session cannot start fails at once, with
 * the reason, rather than after the SDK's 20-second wait for the session. SDK 2.0.1 sends nothing until the server's
 * {@code endpoint} event arrives on the event stream, and only logs a failure of that stream; before the fix every
 * case below waited out that timeout and was reported as a timeout.
 *
 * <p>Each case is held to {@link #FAST}, well under the SDK's 20 seconds.</p>
 */
class LegacySseFailFastTest {

    /** Well under the SDK's 20-second wait for the session, and the connector's 30-second request timeout. */
    private static final Duration FAST = Duration.ofSeconds(5);

    /** The stub listens on loopback, which calls to registered servers refuse. */
    private static final RegisteredUpstreamEgress LOOPBACK = RegisteredUpstreamEgress.loopbackAllowedForTests();

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");

    private HttpServer server;
    private NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private final AtomicInteger requests = new AtomicInteger();
    /** Event streams the stub holds open; one the gateway let go of ends at the stub's next write. */
    private final AtomicInteger openStreams = new AtomicInteger();

    @AfterEach
    void stop() {
        connector.evictAll();
        if (server != null) {
            server.stop(0);
        }
    }

    /** Control: a working legacy SSE server is called as before. */
    @Test
    void aWorkingServerIsCalled() throws Exception {
        startServer(Stub.WORKING);

        McpResponse response = connector.forward(call(baseUrl()));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(String.valueOf(response.getBody())).contains("pong");
    }

    @Test
    void aRefusedConnectionFailsAtOnceAndSaysSo() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        McpResponse response = timed(() -> connector.forward(call("http://127.0.0.1:" + closedPort)));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(response.getErrorMessage()).isEqualTo("MCP call failed: the connection to the MCP server was refused");
    }

    /** A 401 with no body: the SDK's reader sees no line, ends the stream quietly, and nothing failed the session. */
    @Test
    void anEventStreamAnsweredWithAStatusFailsAtOnceAndNamesIt() throws Exception {
        startServer(Stub.STREAM_401);

        McpResponse response = timed(() -> connector.forward(call(baseUrl())));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_upstream_error");
        assertThat(response.getErrorMessage()).isEqualTo("MCP call failed: the MCP server answered HTTP 401");
    }

    /** A 404 page: its first line is not SSE. The status is the reason, not the page. */
    @Test
    void anEventStreamAnsweredWithAPageFailsAtOnceAndNamesTheStatus() throws Exception {
        startServer(Stub.STREAM_404_PAGE);

        McpResponse response = timed(() -> connector.forward(call(baseUrl())));

        assertThat(response.getErrorCode()).isEqualTo("mcp_upstream_error");
        assertThat(response.getErrorMessage()).isEqualTo("MCP call failed: the MCP server answered HTTP 404");
    }

    @Test
    void anEventStreamThatEndsBeforeTheEndpointFailsAtOnce() throws Exception {
        startServer(Stub.STREAM_ENDS);

        McpResponse response = timed(() -> connector.forward(call(baseUrl())));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(response.getErrorMessage()).isEqualTo("MCP call failed: the MCP server closed its event stream");
    }

    /** The message endpoint refuses the POST: the call fails at once, and the event stream is let go. */
    @Test
    void aRefusedMessagePostFailsAtOnce_andLeavesNoStreamOpen() throws Exception {
        startServer(Stub.POST_400);

        McpResponse response = timed(() -> connector.forward(call(baseUrl())));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_server_unavailable");
        awaitNoOpenStream();
    }

    /** An answer over the size limit on the event stream is refused at once as too large. */
    @Test
    void anAnswerOverTheLimitOnTheStreamIsRefusedAtOnce_andLeavesNoStreamOpen() throws Exception {
        startServer(Stub.OVERSIZE);
        connector = new NativeMcpUpstreamConnector(
                ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)), LOOPBACK);

        McpResponse response = timed(() -> connector.forward(call(baseUrl())));

        McpResponseSizeLimitTest.assertRefused(response);
        awaitNoOpenStream();
    }

    /** A session that started, then lost its stream during a call: the call fails at once, not at its timeout. */
    @Test
    void aStreamLostDuringACallFailsTheCallAtOnce() throws Exception {
        startServer(Stub.DROPS_ON_CALL);

        McpResponse response = timed(() -> connector.forward(call(baseUrl())));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(response.getErrorMessage()).isEqualTo("MCP call failed: the MCP server closed its event stream");
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private static McpResponse timed(Supplier<McpResponse> call) {
        long started = System.nanoTime();
        McpResponse response = call.get();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("failed at once, not at the SDK's timeout")
                .isLessThan(FAST);
        return response;
    }

    private void awaitNoOpenStream() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (openStreams.get() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(openStreams).as("event streams still open").hasValue(0);
    }

    private static McpRequest call(String url) {
        McpServer upstream = McpServer.builder().id("row-1").serverId("legacy").workspaceId("ws-1")
                .transport(McpTransport.SSE).url(url).build();
        return McpRequest.builder().workspaceId("ws-1").serverId("legacy").operation("tools/call")
                .toolName("ping").body(Map.of("name", "ping", "arguments", Map.of()))
                .resolvedServer(upstream).build();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // --- the stand-in legacy SSE server ----------------------------------------------------------------------------

    enum Stub { WORKING, STREAM_401, STREAM_404_PAGE, STREAM_ENDS, POST_400, OVERSIZE, DROPS_ON_CALL }

    /**
     * A 2024-11-05 server: {@code GET /sse} opens the event stream and names the message endpoint in an
     * {@code endpoint} event; each {@code POST} there is accepted with 202 and answered on the stream.
     */
    private void startServer(Stub stub) throws IOException {
        BlockingQueue<String> answers = new LinkedBlockingQueue<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            if ("GET".equals(exchange.getRequestMethod())) {
                stream(exchange, stub, answers);
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (stub == Stub.POST_400) {
                byte[] page = "{\"error\":\"bad request\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, page.length);
                exchange.getResponseBody().write(page);
                exchange.close();
                return;
            }
            Matcher id = ID.matcher(body);
            if (id.find()) {
                String result;
                if (body.contains("\"initialize\"")) {
                    String name = stub == Stub.OVERSIZE ? "x".repeat(8192) : "legacy";
                    result = "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},"
                            + "\"serverInfo\":{\"name\":\"" + name + "\",\"version\":\"1\"}}";
                } else if (body.contains("\"tools/call\"") && stub == Stub.DROPS_ON_CALL) {
                    result = null;
                    answers.add(DROP);
                } else if (body.contains("\"tools/call\"")) {
                    result = "{\"content\":[{\"type\":\"text\",\"text\":\"pong\"}],\"isError\":false}";
                } else {
                    result = "{}";
                }
                if (result != null) {
                    answers.add("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
                }
            }
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();
    }

    /** Queued instead of an answer: the stream ends. */
    private static final String DROP = "drop";

    private void stream(HttpExchange exchange, Stub stub, BlockingQueue<String> answers) throws IOException {
        switch (stub) {
            case STREAM_401 -> {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            case STREAM_404_PAGE -> {
                byte[] page = "<html>Not Found</html>\n".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(404, page.length);
                exchange.getResponseBody().write(page);
                exchange.close();
                return;
            }
            default -> {
            }
        }
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        openStreams.incrementAndGet();
        try (OutputStream out = exchange.getResponseBody()) {
            if (stub == Stub.STREAM_ENDS) {
                write(out, ": no endpoint today\n\n");
                return;
            }
            write(out, "event: endpoint\ndata: /message?sessionId=s1\n\n");
            while (true) {
                String answer = answers.poll(100, TimeUnit.MILLISECONDS);
                if (DROP.equals(answer)) {
                    return;   // the server ends the stream instead of answering
                }
                // A comment when there is nothing to send: a stream the gateway let go of fails this write.
                write(out, answer != null ? "event: message\ndata: " + answer + "\n\n" : ": keep-alive\n\n");
            }
        } catch (IOException | InterruptedException gatewayLetGo) {
            // the gateway closed the stream
        } finally {
            openStreams.decrementAndGet();
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
