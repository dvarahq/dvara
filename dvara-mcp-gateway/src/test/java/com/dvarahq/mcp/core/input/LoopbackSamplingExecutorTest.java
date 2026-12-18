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
package com.dvarahq.mcp.core.input;

import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The gateway's sampling model call is an ordinary {@code POST /v1/chat/completions}, made as the caller, so the
 * LLM plane governs it like any other. Asserted against a stub {@code /v1}: the caller's key, the MCP call's trace and
 * session ids, the workspace's model and the server-originated marker go out; the answer comes back as a
 * {@code CreateMessageResult}, and a refusal keeps the LLM plane's own status and code.
 */
class LoopbackSamplingExecutorTest {

    private HttpServer server;
    private final AtomicReference<Map<String, Object>> sent = new AtomicReference<>();
    private final AtomicReference<com.sun.net.httpserver.Headers> headers = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            headers.set(exchange.getRequestHeaders());
            sent.set(JsonMapper.instance().readValue(exchange.getRequestBody().readAllBytes(), Map.class));
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private LoopbackSamplingExecutor executor() {
        return new LoopbackSamplingExecutor(HttpClient.newHttpClient(),
                () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/", Duration.ofSeconds(5));
    }

    private static McpRequest request() {
        return McpRequest.builder().workspaceId("ws-a").serverId("stub-a").toolName("summarise")
                .traceId("trace-abc").sessionId("sess-1").apiKey("dvara_live_key").authMethod("api_key").build();
    }

    private static McpSamplingExecutor.Call call() {
        return new McpSamplingExecutor.Call("ws-model",
                List.of(Map.of("role", "user", "content", "Capital of France?")), 100, 0.2, List.of("END"),
                Map.of("dvara_origin", "mcp_sampling", "mcp_server_id", "stub-a"));
    }

    @Test
    void itCallsTheLlmPlaneAsTheCaller_andReturnsACreateMessageResult() {
        answer = """
                {"id":"c1","model":"gpt-4o-mini-2024","choices":[{"index":0,"message":{"role":"assistant",
                "content":"Paris."},"finish_reason":"stop"}],"usage":{"total_tokens":17}}""";

        McpSamplingExecutor.Outcome outcome = executor().complete(request(), call());

        assertThat(headers.get().getFirst("Authorization")).isEqualTo("Bearer dvara_live_key");
        assertThat(headers.get().getFirst("X-Trace-ID")).isEqualTo("trace-abc");
        assertThat(headers.get().getFirst("X-Session-Id")).isEqualTo("sess-1");
        assertThat(sent.get()).containsEntry("model", "ws-model").containsEntry("max_tokens", 100)
                .containsEntry("temperature", 0.2).containsEntry("stop", List.of("END"))
                .containsEntry("stream", false)
                .containsEntry("metadata", Map.of("dvara_origin", "mcp_sampling", "mcp_server_id", "stub-a"));
        assertThat(outcome.succeeded()).isTrue();
        assertThat(outcome.result()).isEqualTo(Map.of("role", "assistant",
                "content", Map.of("type", "text", "text", "Paris."), "model", "gpt-4o-mini-2024",
                "stopReason", "endTurn"));
        assertThat(outcome.tokensTotal()).isEqualTo(17);
    }

    /** The model call a server asked for is costed to the tool call's end user and tags. */
    @Test
    void theToolCallsEndUserAndTagsReachTheModelCall() {
        answer = """
                {"id":"c1","model":"m","choices":[{"index":0,"message":{"role":"assistant",
                "content":"ok"},"finish_reason":"stop"}],"usage":{"total_tokens":3}}""";
        McpRequest request = request();
        request.setAttribution(
                com.dvarahq.gateway.core.attribution.CallerAttribution.parse("cust-42", "booking=B-1042", null));

        executor().complete(request, call());

        assertThat(sent.get()).containsEntry("user", "cust-42")
                .containsEntry("metadata", Map.of("dvara_origin", "mcp_sampling", "mcp_server_id", "stub-a",
                        "tags", Map.of("booking", "B-1042")));
        assertThat(headers.get().getFirst("X-Session-Id")).isEqualTo("sess-1");
    }

    @Test
    void aRefusalKeepsTheLlmPlanesStatusAndCode() {
        status = 403;
        answer = """
                {"error":{"message":"Model not allowed for this workspace","type":"invalid_request_error",
                "code":"model_not_allowed"}}""";

        McpSamplingExecutor.Outcome outcome = executor().complete(request(), call());

        assertThat(outcome.succeeded()).isFalse();
        assertThat(outcome.status()).isEqualTo(403);
        assertThat(outcome.errorCode()).isEqualTo("model_not_allowed");
        assertThat(outcome.errorMessage()).isEqualTo("Model not allowed for this workspace");
    }

    @Test
    void aLengthStopIsMaxTokens() {
        assertThat(LoopbackSamplingExecutor.stopReason("length")).isEqualTo("maxTokens");
        assertThat(LoopbackSamplingExecutor.stopReason("stop")).isEqualTo("endTurn");
        assertThat(LoopbackSamplingExecutor.stopReason("content_filter")).isEqualTo("content_filter");
    }

    @Test
    void anUnreachableOrUnknownLlmPlane_failsWithoutSendingAnything() {
        McpSamplingExecutor.Outcome none = new LoopbackSamplingExecutor(HttpClient.newHttpClient(), () -> null,
                Duration.ofSeconds(1)).complete(request(), call());
        assertThat(none.succeeded()).isFalse();
        assertThat(none.errorCode()).isEqualTo("llm_plane_unavailable");

        int port = server.getAddress().getPort();
        server.stop(0);
        McpSamplingExecutor.Outcome down = new LoopbackSamplingExecutor(HttpClient.newHttpClient(),
                () -> "http://127.0.0.1:" + port, Duration.ofSeconds(1)).complete(request(), call());
        assertThat(down.status()).isZero();
        assertThat(down.errorCode()).isEqualTo("llm_plane_unavailable");
    }
    /**
     * Each model call carries a ticket naming the server that asked, which the LLM plane's filter looks up.
     * While the call runs the ticket resolves to the server, the operation, the tool and the task; once it returns the
     * ticket is closed, so it cannot be replayed.
     */
    @Test
    void eachCallCarriesAOneCallTicket_thatNamesTheServer_andIsClosedWhenTheCallReturns() {
        McpSamplingTickets tickets = new McpSamplingTickets();
        AtomicReference<com.dvarahq.gateway.core.mcp.McpSamplingOrigin> seen = new AtomicReference<>();
        server.removeContext("/v1/chat/completions");
        server.createContext("/v1/chat/completions", exchange -> {
            seen.set(tickets.find(exchange.getRequestHeaders().getFirst(McpSamplingTickets.HEADER)));
            headers.set(exchange.getRequestHeaders());
            byte[] body = """
                    {"model":"m","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        McpRequest task = McpRequest.builder().workspaceId("ws-a").serverId("stub-a").operation("tasks/get")
                .taskToolName("summarise").taskRef("t-ref-1").traceId("trace-abc").apiKey("dvara_live_key")
                .authMethod("api_key").build();

        McpSamplingExecutor.Outcome outcome = new LoopbackSamplingExecutor(HttpClient.newHttpClient(),
                () -> "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofSeconds(5), tickets)
                .complete(task, call());

        assertThat(outcome.succeeded()).isTrue();
        String ticket = headers.get().getFirst(McpSamplingTickets.HEADER);
        assertThat(ticket).hasSizeGreaterThanOrEqualTo(43);
        assertThat(seen.get()).isEqualTo(new com.dvarahq.gateway.core.mcp.McpSamplingOrigin(
                "ws-a", "stub-a", "tasks/get", "summarise", "t-ref-1"));
        assertThat(tickets.find(ticket)).isNull();
        assertThat(tickets.openCount()).isZero();
    }

    @Test
    void withoutTickets_noTicketHeaderIsSent() {
        answer = """
                {"model":"m","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""";

        executor().complete(request(), call());

        assertThat(headers.get().getFirst(McpSamplingTickets.HEADER)).isNull();
    }

    /** With tool use, the server's tools go out as chat tools and the model's tool calls come back as tool_use. */
    @Test
    void toolsGoOutAsChatTools_andToolCallsComeBackAsToolUse() {
        answer = """
                {"id":"c1","model":"m-1","choices":[{"index":0,"message":{"role":"assistant","content":null,
                "tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather",
                "arguments":"{\\"city\\":\\"Paris\\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"total_tokens":9}}""";
        List<Map<String, Object>> tools = List.of(Map.of("type", "function",
                "function", Map.of("name", "get_weather", "parameters", Map.of("type", "object"))));

        McpSamplingExecutor.Outcome outcome = executor().complete(request(), new McpSamplingExecutor.Call("ws-model",
                List.of(Map.of("role", "user", "content", "Weather?")), 100, null, null,
                Map.of("dvara_origin", "mcp_sampling"), tools, "auto"));

        assertThat(sent.get()).containsEntry("tools", tools).containsEntry("tool_choice", "auto");
        assertThat(outcome.succeeded()).isTrue();
        assertThat(outcome.result()).containsEntry("stopReason", "toolUse").containsEntry("content",
                List.of(Map.of("type", "tool_use", "id", "call_1", "name", "get_weather",
                        "input", Map.of("city", "Paris"))));
    }

    @Test
    void withoutTools_noToolFieldsGoOut() {
        answer = """
                {"id":"c1","model":"m","choices":[{"index":0,"message":{"role":"assistant",
                "content":"ok"},"finish_reason":"stop"}],"usage":{"total_tokens":3}}""";

        executor().complete(request(), call());

        assertThat(sent.get()).doesNotContainKeys("tools", "tool_choice");
    }

    @Test
    void toolCallArgumentsThatAreNotAnObject_failTheCall() {
        answer = """
                {"id":"c1","model":"m","choices":[{"index":0,"message":{"role":"assistant","content":null,
                "tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather",
                "arguments":"[1,2]"}}]},"finish_reason":"tool_calls"}]}""";

        McpSamplingExecutor.Outcome outcome = executor().complete(request(), call());

        assertThat(outcome.succeeded()).isFalse();
        assertThat(outcome.status()).isEqualTo(502);
    }
}
