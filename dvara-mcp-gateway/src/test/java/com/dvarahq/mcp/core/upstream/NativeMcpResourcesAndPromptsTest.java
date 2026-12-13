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
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The native connector forwards resources, resource templates, prompts and completions to a native MCP server
 * through the SDK client, as it forwards tools. Each test runs against a real HTTP server speaking Streamable HTTP.
 * A server that did not declare the feature is not asked.
 */
class NativeMcpResourcesAndPromptsTest {

    /** The test servers listen on loopback, which calls to registered servers refuse. */
    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private HttpServer server;
    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    /** Every request the server received after initialize: its method and params. */
    private final List<Map<String, Object>> received = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        connector.evictAll();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void resourcesAreListedAndRead() throws Exception {
        start(Map.of("resources", Map.of(), "prompts", Map.of(), "completions", Map.of()));

        McpResponse listed = connector.forward(call("resources/list", Map.of()));
        assertThat(listed.getHttpStatus()).isEqualTo(200);
        assertThat((List<?>) listed.getBody().get("resources")).hasSize(1);
        assertThat(listed.getBody().toString()).contains("file:///readme.md");

        McpResponse templates = connector.forward(call("resources/templates/list", Map.of()));
        assertThat(templates.getBody().toString()).contains("repo://{owner}/{name}");

        McpResponse read = connector.forward(call("resources/read", Map.of("uri", "file:///readme.md")));
        assertThat(read.getHttpStatus()).isEqualTo(200);
        assertThat(read.getBody().toString()).contains("hello from readme");
        assertThat(lastParams("resources/read")).containsEntry("uri", "file:///readme.md");
    }

    @Test
    void promptsAreListedAndGot_andCompletionsAsked() throws Exception {
        start(Map.of("resources", Map.of(), "prompts", Map.of(), "completions", Map.of()));

        assertThat(connector.forward(call("prompts/list", Map.of())).getBody().toString()).contains("greet");

        McpResponse got = connector.forward(call("prompts/get",
                Map.of("name", "greet", "arguments", Map.of("who", "Ada"))));
        assertThat(got.getHttpStatus()).isEqualTo(200);
        assertThat(got.getBody().toString()).contains("Hello Ada");
        assertThat(lastParams("prompts/get")).containsEntry("name", "greet")
                .containsEntry("arguments", Map.of("who", "Ada"));

        McpResponse completed = connector.forward(call("completion/complete", Map.of(
                "ref", Map.of("type", "ref/prompt", "name", "greet"),
                "argument", Map.of("name", "who", "value", "A"))));
        assertThat(completed.getHttpStatus()).isEqualTo(200);
        assertThat(completed.getBody().toString()).contains("Ada");
        assertThat(lastParams("completion/complete").get("ref")).isEqualTo(Map.of("type", "ref/prompt", "name", "greet"));
    }

    /** A server that did not declare a feature is told nothing: the gateway refuses with its own code. */
    @Test
    void aFeatureTheServerDidNotDeclareIsNotAsked() throws Exception {
        start(Map.of("tools", Map.of()));

        McpResponse resources = connector.forward(call("resources/list", Map.of()));
        McpResponse prompts = connector.forward(call("prompts/get", Map.of("name", "greet")));
        McpResponse completion = connector.forward(call("completion/complete", Map.of(
                "ref", Map.of("type", "ref/prompt", "name", "greet"),
                "argument", Map.of("name", "who", "value", "A"))));

        for (McpResponse response : List.of(resources, prompts, completion)) {
            assertThat(response.getHttpStatus()).isEqualTo(404);
            assertThat(response.getErrorCode()).isEqualTo(NativeMcpUpstreamConnector.CAPABILITY_NOT_OFFERED);
        }
        assertThat(resources.getErrorMessage()).contains("resources");
        assertThat(prompts.getErrorMessage()).contains("prompts");
        assertThat(completion.getErrorMessage()).contains("completions");
        assertThat(received).isEmpty();
    }

    /** A body that is not the operation's request is the caller's mistake, found before the server is asked. */
    @Test
    void aReadWithNoUriIsRefusedBeforeTheServerIsAsked() throws Exception {
        start(Map.of("resources", Map.of()));

        McpResponse response = connector.forward(call("resources/read", Map.of()));

        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("invalid_request");
        assertThat(response.getErrorMessage()).contains("\"uri\"");
        assertThat(received).isEmpty();
    }

    /** A subscription is not forwarded: /mcp is stateless and could not deliver an update. */
    @Test
    void aSubscriptionIsNotForwarded() throws Exception {
        start(Map.of("resources", Map.of("subscribe", true)));

        McpResponse response = connector.forward(call("resources/subscribe", Map.of("uri", "file:///readme.md")));

        assertThat(response.getHttpStatus()).isEqualTo(501);
        assertThat(response.getErrorCode()).isEqualTo("mcp_operation_not_supported");
        assertThat(received).isEmpty();
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private Map<String, Object> lastParams(String method) {
        return received.stream().filter(r -> method.equals(r.get("method")))
                .reduce((a, b) -> b).map(NativeMcpResourcesAndPromptsTest::params).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> params(Map<String, Object> request) {
        return request.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
    }

    private McpRequest call(String operation, Map<String, Object> body) {
        McpServer upstream = McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP)
                .url("http://127.0.0.1:" + server.getAddress().getPort()).endpointPath("/mcp").build();
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation(operation).body(body)
                .resolvedServer(upstream).build();
    }

    /** A Streamable HTTP MCP server declaring {@code capabilities}, with one resource, template and prompt. */
    @SuppressWarnings("unchecked")
    private void start(Map<String, Object> capabilities) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders("DELETE".equals(exchange.getRequestMethod()) ? 200 : 405, -1);
                exchange.close();
                return;
            }
            Map<String, Object> request = JSON.readValue(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Map.class);
            Object id = request.get("id");
            String method = String.valueOf(request.get("method"));
            if (id == null) {
                exchange.sendResponseHeaders(202, -1);   // a notification
                exchange.close();
                return;
            }
            if ("server/discover".equals(method)) {
                // The connector asks first whether the server speaks 2026-07-28. This one is a 2025 server:
                // a request outside a session is refused, with no modern error, so the connector uses initialize.
                byte[] refusal = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32600,\"message\":\"no session\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, refusal.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(refusal);
                }
                return;
            }
            Object result;
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().add("Mcp-Session-Id", "session-1");
                result = Map.of("protocolVersion", params(request).get("protocolVersion"),
                        "capabilities", capabilities, "serverInfo", Map.of("name", "stub", "version", "1"));
            } else {
                received.add(request);
                result = switch (method) {
                    case "resources/list" -> Map.of("resources", List.of(
                            Map.of("uri", "file:///readme.md", "name", "readme", "description", "The readme")));
                    case "resources/templates/list" -> Map.of("resourceTemplates", List.of(
                            Map.of("uriTemplate", "repo://{owner}/{name}", "name", "repo")));
                    case "resources/read" -> Map.of("contents", List.of(Map.of(
                            "uri", params(request).get("uri"), "mimeType", "text/markdown",
                            "text", "hello from readme")));
                    case "prompts/list" -> Map.of("prompts", List.of(Map.of("name", "greet")));
                    case "prompts/get" -> Map.of("messages", List.of(Map.of("role", "user", "content",
                            Map.of("type", "text", "text", "Hello "
                                    + ((Map<String, Object>) params(request).get("arguments")).get("who")))));
                    case "completion/complete" -> Map.of("completion",
                            Map.of("values", List.of("Ada", "Alan"), "hasMore", false));
                    default -> Map.of();
                };
            }
            byte[] bytes = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result", result))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }
}
