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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Streamable HTTP MCP server that restarts forgets its sessions, and answers the gateway's pooled session id
 * with 404, as the specification says. The first tool call after the restart failed with 502
 * {@code mcp_server_unavailable}; the second worked. The gateway now starts a new session and sends the call once
 * more, but only for that answer: the server refused the request before running it.
 */
class NativeMcpStaleSessionTest {

    /** The test server listens on loopback, which calls to registered servers refuse. */
    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");
    private static final Pattern VERSION = Pattern.compile("\"protocolVersion\"\\s*:\\s*\"([^\"]+)\"");

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private final Set<String> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sessionCounter = new AtomicInteger();
    private final AtomicInteger initializes = new AtomicInteger();
    /** Tool calls the server ran: a refused request is never run. */
    private final AtomicInteger toolCallsRun = new AtomicInteger();
    private final AtomicInteger staleRefusals = new AtomicInteger();
    private final AtomicBoolean refuseInitialize = new AtomicBoolean();
    private HttpServer server;

    @AfterEach
    void stop() {
        connector.evictAll();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void theFirstCallAfterARestartSucceeds() throws Exception {
        start();
        assertThat(connector.forward(call()).getHttpStatus()).isEqualTo(200);

        restart();
        McpResponse afterRestart = connector.forward(call());

        assertThat(afterRestart.getHttpStatus()).isEqualTo(200);
        assertThat(afterRestart.getErrorCode()).isNull();
        assertThat(String.valueOf(afterRestart.getBody())).contains("ran");
        assertThat(staleRefusals.get()).as("the stale session was refused once").isEqualTo(1);
        // The gateway starts one new session. The SDK may also start one on the dropped client before it is closed.
        assertThat(initializes.get()).as("a new session, and no loop").isBetween(2, 3);
        assertThat(toolCallsRun.get()).as("each call ran exactly once").isEqualTo(2);
    }

    @Test
    void aServerThatCannotStartANewSessionIsUnavailableWithNoFurtherRetry() throws Exception {
        start();
        assertThat(connector.forward(call()).getHttpStatus()).isEqualTo(200);

        restart();
        refuseInitialize.set(true);
        McpResponse afterRestart = connector.forward(call());

        assertThat(afterRestart.getHttpStatus()).isEqualTo(502);
        assertThat(afterRestart.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(staleRefusals.get()).isEqualTo(1);
        assertThat(initializes.get()).as("one attempt at a new session (and the SDK's own), no loop").isBetween(2, 3);
        assertThat(toolCallsRun.get()).isEqualTo(1);
    }

    @Test
    void aServerThatIsDownIsOne502AndNoRetry() throws Exception {
        start();
        assertThat(connector.forward(call()).getHttpStatus()).isEqualTo(200);

        server.stop(0);
        McpResponse down = connector.forward(call());

        assertThat(down.getHttpStatus()).isEqualTo(502);
        assertThat(down.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(initializes.get()).isEqualTo(1);
    }

    @Test
    void onlyTheUnknownSessionAnswerIsRetried() {
        assertThat(NativeMcpUpstreamConnector.sessionNotFound(new RuntimeException("wrapped",
                new io.modelcontextprotocol.spec.McpTransportSessionNotFoundException("s-1")))).isTrue();
        assertThat(NativeMcpUpstreamConnector.sessionNotFound(
                new RuntimeException(new java.util.concurrent.TimeoutException("read timed out")))).isFalse();
        assertThat(NativeMcpUpstreamConnector.sessionNotFound(new IllegalStateException("500"))).isFalse();
    }

    // --- the stand-in server ---------------------------------------------------------------------------------------

    /** A server restart: every session it handed out is forgotten. */
    private void restart() {
        sessions.clear();
    }

    private void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(sessionId != null && sessions.remove(sessionId) ? 200 : 404, -1);
                exchange.close();
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean initialize = body.contains("\"initialize\"");
            if (!initialize && (sessionId == null || !sessions.contains(sessionId))) {
                // The specification: a server that does not know the session id answers 404.
                if (body.contains("\"tools/call\"")) {
                    staleRefusals.incrementAndGet();
                }
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            Matcher id = ID.matcher(body);
            if (!id.find()) {
                exchange.sendResponseHeaders(202, -1);   // a notification
                exchange.close();
                return;
            }
            String result;
            if (initialize) {
                initializes.incrementAndGet();
                if (refuseInitialize.get()) {
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    return;
                }
                String fresh = "session-" + sessionCounter.incrementAndGet();
                sessions.add(fresh);
                exchange.getResponseHeaders().add("Mcp-Session-Id", fresh);
                Matcher version = VERSION.matcher(body);
                result = "{\"protocolVersion\":\"" + (version.find() ? version.group(1) : "2025-11-25")
                        + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"restartable\",\"version\":\"1\"}}";
            } else if (body.contains("\"tools/call\"")) {
                toolCallsRun.incrementAndGet();
                result = "{\"content\":[{\"type\":\"text\",\"text\":\"ran\"}],\"isError\":false}";
            } else if (body.contains("\"tools/list\"")) {
                result = "{\"tools\":[{\"name\":\"echo\",\"inputSchema\":{\"type\":\"object\"}}]}";
            } else {
                result = "{}";
            }
            json(exchange, "{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
        });
        server.start();
    }

    private static void json(HttpExchange exchange, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private McpServer upstream() {
        return McpServer.builder().id("row-1").serverId("restartable").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP)
                .url("http://127.0.0.1:" + server.getAddress().getPort()).endpointPath("/mcp").build();
    }

    private McpRequest call() {
        return McpRequest.builder().workspaceId("ws-1").serverId("restartable").operation("tools/call")
                .toolName("echo").body(Map.of("name", "echo", "arguments", Map.of()))
                .resolvedServer(upstream()).build();
    }
}
