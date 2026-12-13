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

import com.dvarahq.gateway.core.auth.BusinessStreamActor;
import com.dvarahq.gateway.core.mcp.McpBusinessTasks;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.mcp.server.web.McpBusinessStreamController;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.FutureTask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpUpstreamCancellationTest {
    private final HttpClient client = new GuardedJdkHttpClient.Clients(
            RegisteredUpstreamEgress.loopbackAllowedForTests()).builder().build();

    @Test
    void asyncCancellationBeforeHeadersClosesOnlyTheCancelledConnection() throws Exception {
        try (var server = listener()) {
            var request = HttpRequest.newBuilder(endpoint(server)).GET().build();
            var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            try (var peer = accepted(server)) {
                var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                try (var other = accepted(server)) {
                    assertThat(first.cancel(true)).isTrue();
                    assertClosed(peer);
                    other.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                            + "Connection: close\r\n\r\nok").getBytes(StandardCharsets.US_ASCII));
                    assertThat(second.get(3, java.util.concurrent.TimeUnit.SECONDS).body()).isEqualTo("ok");
                }
            }
        }
    }

    @Test
    void interruptingTheToolCallBeforeHeadersClosesTheSocket() throws Exception {
        interruptTool(false);
    }

    @Test
    void interruptingTheToolCallDuringTheResponseClosesTheSocket() throws Exception {
        interruptTool(true);
    }

    @Test
    void revokingTheBusinessLeaseDisconnectsTheWaitingUpstream() throws Exception {
        try (var server = listener()) {
            var alive = new AtomicBoolean(true);
            var actor = new BusinessStreamActor("desk", "https://issuer.example|binding", UUID.randomUUID(),
                    UUID.randomUUID(), UUID.randomUUID(), alive::get);
            var leases = mock(McpBusinessTasks.class);
            when(leases.openStream(any())).thenReturn(Optional.of(actor));
            var tools = mock(McpGatewayService.class);
            var mcp = new StatelessMcpClient(client, endpoint(server), new JacksonMcpJsonMapperSupplier().get(),
                    Duration.ofSeconds(30), Map.of("name", "test", "version", "1"));
            when(tools.execute(any())).thenAnswer(call -> {
                mcp.send("2026-07-28", "tools/call", Map.of("name", "lookup"), Map.of(), null, Map.of());
                throw new AssertionError("unexpected upstream result");
            });
            var controller = new McpBusinessStreamController(leases, tools, JsonMapper.builder().build());
            var request = new MockHttpServletRequest("POST", "/mcp/desk/tools/stream");
            request.addHeader("Authorization", "DPoP fixture");
            request.addHeader("DPoP", "proof");
            var response = controller.open("desk", Map.of("name", "lookup", "arguments", Map.of()), request);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            try (var peer = accepted(server)) {
                alive.set(false);
                assertClosed(peer);
            }
        }
    }

    @Test
    void interruptHandshakeToolWhileWaitingForHeaders() throws Exception {
        var connector = new NativeMcpUpstreamConnector(null, RegisteredUpstreamEgress.loopbackAllowedForTests());
        try (var server = listener()) {
            var desk = McpServer.builder().id("row").serverId("desk").workspaceId("ws")
                    .transport(McpTransport.STREAMABLE_HTTP).url("http://127.0.0.1:" + server.getLocalPort())
                    .endpointPath("/mcp").build();
            var call = McpRequest.builder().workspaceId("ws").serverId("desk").operation("tools/call")
                    .toolName("lookup").body(new java.util.LinkedHashMap<>(Map.of("name", "lookup",
                            "arguments", Map.of()))).resolvedServer(desk).build();
            var task = new FutureTask<>(() -> connector.forward(call));
            Thread.startVirtualThread(task);
            var mapper = JsonMapper.builder().build();
            for (int attempt = 0; attempt < 8; attempt++) {
                var body = new StringBuilder();
                try (var peer = accepted(server, body)) {
                    var doc = body.isEmpty() ? mapper.createObjectNode() : mapper.readTree(body.toString());
                    String method = doc.path("method").asString("");
                    if ("tools/call".equals(method)) {
                        assertThat(call.getUpstreamProtocolVersion()).isEqualTo("2025-03-26");
                        assertThat(task.cancel(true)).isTrue();
                        assertClosed(peer);
                        return;
                    }
                    String status = "405 Method Not Allowed";
                    String reply = "";
                    if ("initialize".equals(method)) {
                        status = "200 OK";
                        reply = mapper.writeValueAsString(Map.of("jsonrpc", "2.0", "id", doc.get("id"),
                                "result", Map.of("protocolVersion", "2025-03-26", "capabilities", Map.of("tools", Map.of()),
                                        "serverInfo", Map.of("name", "desk", "version", "1"))));
                    } else if (method.startsWith("notifications/")) {
                        status = "202 Accepted";
                    }
                    peer.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\n"
                            + "Connection: close\r\nContent-Length: " + reply.length() + "\r\n\r\n" + reply)
                            .getBytes(StandardCharsets.UTF_8));
                }
            }
            throw new AssertionError("tool was never called");
        } finally {
            connector.evictAll();
        }
    }

    private void interruptTool(boolean respond) throws Exception {
        try (var server = listener()) {
            var mcp = new StatelessMcpClient(client, endpoint(server), new JacksonMcpJsonMapperSupplier().get(),
                    Duration.ofSeconds(30), Map.of("name", "test", "version", "1"));
            var streaming = new java.util.concurrent.CountDownLatch(1);
            var progress = new StatelessMcpClient.Progress("test", (value, total, message) -> streaming.countDown());
            var task = new FutureTask<>(() -> mcp.send("2026-07-28", "tools/call",
                    Map.of("name", "lookup"), Map.of(), null, Map.of(), progress));
            Thread.startVirtualThread(task);
            try (var peer = accepted(server)) {
                if (respond) {
                    peer.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                            + "Connection: close\r\n\r\n"
                            + "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\","
                            + "\"params\":{\"progressToken\":\"test\",\"progress\":1}}\n\n").getBytes(StandardCharsets.US_ASCII));
                    assertThat(streaming.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                }
                assertThat(task.cancel(true)).isTrue();
                assertClosed(peer);
            }
        }
    }

    private static ServerSocket listener() throws IOException {
        var server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(5000);
        return server;
    }

    private static URI endpoint(ServerSocket server) {
        return URI.create("http://127.0.0.1:" + server.getLocalPort() + "/mcp");
    }

    private static Socket accepted(ServerSocket server) throws IOException {
        return accepted(server, new StringBuilder());
    }

    private static Socket accepted(ServerSocket server, StringBuilder body) throws IOException {
        var peer = server.accept();
        peer.setSoTimeout(3000);
        var headers = new StringBuilder();
        while (!headers.toString().endsWith("\r\n\r\n")) {
            int value = peer.getInputStream().read();
            if (value == -1 || headers.length() > 16384) throw new IOException("missing request headers");
            headers.append((char) value);
        }
        for (String line : headers.toString().split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                int length = Integer.parseInt(line.substring(15).trim());
                body.append(new String(peer.getInputStream().readNBytes(length), StandardCharsets.UTF_8));
            }
        }
        return peer;
    }

    private static void assertClosed(Socket peer) throws IOException {
        try {
            assertThat(peer.getInputStream().read()).isEqualTo(-1);
        } catch (java.net.SocketException reset) {
            assertThat(reset.getMessage()).containsIgnoringCase("reset");
        }
    }
}
