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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The gateway syncs and calls an upstream MCP server that starts every event stream with an SSE
 * {@code retry:} field, as TypeScript SDK servers with resumability on do (SEP-1699). SDK 2.0.1 failed the session on
 * that line ("Invalid SSE response ... Line: retry: 5000"). The gateway filtered such lines out until SDK 2.1.0 ignored them
 * itself; this test now holds the SDK to that.
 *
 * <p>The stand-in below answers every request on one real HTTP connection, as such a server does: an event stream
 * whose first event is the priming event ({@code id}, {@code retry} and empty {@code data}), then the answer.</p>
 */
class NativeMcpSseRetryFieldTest {

    /** The test servers listen on loopback, which calls to registered servers refuse. */
    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");
    private static final Pattern VERSION = Pattern.compile("\"protocolVersion\"\\s*:\\s*\"([^\"]+)\"");

    private HttpServer server;
    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);

    @AfterEach
    void stop() {
        connector.evictAll();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void aServerThatSendsRetryCanBeSyncedAndCalled() throws Exception {
        startResumableServer("\n", false, "hello");

        McpSchema.ListToolsResult tools = connector.listTools(upstream(), null);
        McpResponse call = connector.forward(call());

        assertThat(tools.tools()).extracting(McpSchema.Tool::name).containsExactly("echo");
        assertThat(call.getHttpStatus()).isEqualTo(200);
        assertThat(call.getErrorCode()).isNull();
        assertThat(String.valueOf(call.getBody())).contains("hello");
    }

    /** A {@code retry:} line split between two network writes, with CRLF line endings, is dropped all the same. */
    @Test
    void aRetryLineSplitAcrossWritesIsDroppedToo() throws Exception {
        startResumableServer("\r\n", true, "split");

        McpResponse call = connector.forward(call());

        assertThat(call.getHttpStatus()).isEqualTo(200);
        assertThat(String.valueOf(call.getBody())).contains("split");
    }

    /** The limits still count the answer as the server sent it. */
    @Test
    void theResponseLimitStillHoldsOnSuchAStream() throws Exception {
        startResumableServer("\n", false, "x".repeat(8192));
        NativeMcpUpstreamConnector limited = new NativeMcpUpstreamConnector(
                ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)), LOOPBACK);
        try {
            McpResponse call = limited.forward(call());

            McpResponseSizeLimitTest.assertRefused(call);
        } finally {
            limited.evictAll();
        }
    }

    // --- the stand-in server ---------------------------------------------------------------------------------------

    /**
     * A Streamable HTTP server with resumability on: each answer is an event stream that opens with a priming event
     * carrying {@code retry: 5000}. With {@code split}, the {@code retry:} line goes out in two writes.
     */
    private void startResumableServer(String eol, boolean split, String toolText) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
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
            String result;
            if (body.contains("\"initialize\"")) {
                Matcher version = VERSION.matcher(body);
                exchange.getResponseHeaders().add("Mcp-Session-Id", "session-1");
                result = "{\"protocolVersion\":\"" + (version.find() ? version.group(1) : "2025-11-25")
                        + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"resumable\",\"version\":\"1\"}}";
            } else if (body.contains("\"tools/list\"")) {
                result = "{\"tools\":[{\"name\":\"echo\",\"inputSchema\":{\"type\":\"object\"}}]}";
            } else if (body.contains("\"tools/call\"")) {
                result = "{\"content\":[{\"type\":\"text\",\"text\":\"" + toolText + "\"}],\"isError\":false}";
            } else {
                result = "{}";
            }
            stream(exchange, eol, split, "{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
        });
        server.start();
    }

    /** The answer as the TypeScript SDK writes it: the priming event, then the message event. */
    private static void stream(HttpExchange exchange, String eol, boolean split, String message) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            if (split) {
                write(out, "id: prime-1" + eol + "ret");
                pause();
                write(out, "ry: 5000" + eol + "data: " + eol + eol);
            } else {
                write(out, "id: prime-1" + eol + "retry: 5000" + eol + "data: " + eol + eol);
            }
            write(out, "event: message" + eol + "id: event-1" + eol + "data: " + message + eol + eol);
        } catch (IOException gatewayStoppedReading) {
            // expected once the gateway refuses an answer over its limit
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private McpServer upstream() {
        return McpServer.builder().id("row-1").serverId("resumable").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP)
                .url("http://127.0.0.1:" + server.getAddress().getPort()).endpointPath("/mcp").build();
    }

    private McpRequest call() {
        return McpRequest.builder().workspaceId("ws-1").serverId("resumable").operation("tools/call")
                .toolName("echo").body(Map.of("name", "echo", "arguments", Map.of()))
                .resolvedServer(upstream()).build();
    }
}
