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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MCP {@code 2026-07-28} on {@code /mcp}, at the protocol level. Each test POSTs what a 2026-07-28 client sends
 * (no {@code initialize}, the three headers, the per-request {@code _meta}) through {@link NativeMcpServlet},
 * {@link McpHeaderGate} and the real {@link DvaraNativeMcpHandler}, with the governed chain mocked, and checks the
 * HTTP status and JSON-RPC body the 2026-07-28 specification requires. The SDK transport, which speaks only the
 * handshake revisions, is a mock that must not be reached by a 2026-07-28 request, and must still be reached by an
 * older one.
 */
class NativeMcpStatelessCoreTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();
    private static final String V = "2026-07-28";
    /** A tool whose schema mirrors three parameters into headers, one of them nested. */
    private static final Map<String, Object> QUERY_SCHEMA = Map.of("type", "object", "properties", Map.of(
            "region", Map.of("type", "string", "x-mcp-header", "Region"),
            "limit", Map.of("type", "integer", "x-mcp-header", "Limit"),
            "target", Map.of("type", "object", "properties", Map.of(
                    "tenant", Map.of("type", "string", "x-mcp-header", "Tenant"))),
            "sql", Map.of("type", "string")));

    private HttpServletStatelessServerTransport transport;
    private McpServerRepository servers;
    private McpGatewayService gateway;
    private NativeMcpServlet servlet;

    @BeforeEach
    void setUp() {
        transport = mock(HttpServletStatelessServerTransport.class);
        servers = mock(McpServerRepository.class);
        gateway = mock(McpGatewayService.class);
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(McpServer.builder().serverId("github")
                .workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .toolCatalog(List.of(McpToolDefinition.builder().name("search").description("Search code")
                        .inputSchema(Map.of("type", "object")).build()))
                .build()));
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "found 3")))).build());
        servlet = pod();
    }

    /** One gateway pod: its own servlet, handler and gate, over the shared workspace configuration. */
    private NativeMcpServlet pod() {
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(any(), any())).thenReturn(GuardrailScanResult.EMPTY);
        DvaraNativeMcpHandler handler = new DvaraNativeMcpHandler(servers, gateway, guardrail, JSON,
                mock(VirtualMcpResolver.class), "9.9.9");
        NativeMcpServlet pod = new NativeMcpServlet(transport, handler, JSON, 1024 * 1024);
        pod.setHeaderGate(new McpHeaderGate(servers, mock(VirtualMcpResolver.class), mock(AuditWriter.class),
                new SimpleMeterRegistry()));
        return pod;
    }

    private static Map<String, Object> meta() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("io.modelcontextprotocol/protocolVersion", V);
        meta.put("io.modelcontextprotocol/clientInfo", Map.of("name", "claude-code", "version", "3.0"));
        meta.put("io.modelcontextprotocol/clientCapabilities", Map.of());
        return meta;
    }

    private static String body(Object id, String method, Map<String, Object> params) throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        return JSON.writeValueAsString(message);
    }

    /** The headers a 2026-07-28 client sends for a method, with {@code Mcp-Name} when one is given. */
    private static Map<String, String> headers(String method, String name) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("MCP-Protocol-Version", V);
        headers.put("Mcp-Method", method);
        if (name != null) {
            headers.put("Mcp-Name", name);
        }
        return headers;
    }

    private MockHttpServletResponse post(NativeMcpServlet target, String body, Map<String, String> headers)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Accept", "application/json, text/event-stream");
        headers.forEach(request::addHeader);
        request.setAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR, "ws-1");
        request.setAttribute(NativeMcpEndpointFilter.RAW_KEY_ATTR, "dvara_key");
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, List.of());
        MockHttpServletResponse response = new MockHttpServletResponse();
        target.service(request, response);
        return response;
    }

    private MockHttpServletResponse post(String body, Map<String, String> headers) throws Exception {
        return post(servlet, body, headers);
    }

    private MockHttpServletResponse toolCall(Object id, String name, Map<String, String> headers) throws Exception {
        return post(body(id, "tools/call", new LinkedHashMap<>(Map.of("name", name, "arguments", Map.of("q", "x"),
                "_meta", meta()))), headers);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> answer(MockHttpServletResponse response) throws Exception {
        return JSON.readValue(response.getContentAsString(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(MockHttpServletResponse response) throws Exception {
        Map<String, Object> answer = answer(response);
        assertThat(answer.get("error")).as("no error: %s", answer).isNull();
        return (Map<String, Object>) answer.get("result");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(MockHttpServletResponse response) throws Exception {
        return (Map<String, Object>) answer(response).get("error");
    }

    // --- served, with no handshake -------------------------------------------------------------------------------

    /**
     * Main success scenario: a tool call with no {@code initialize} before it runs through the governed chain, and its
     * result carries what 2026-07-28 requires of every result.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aToolCallWithNoHandshakeIsGovernedAndAnsweredAsTheRevisionRequires() throws Exception {
        MockHttpServletResponse response = toolCall(1, "github__search", headers("tools/call", "github__search"));

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> result = result(response);
        assertThat(result).containsEntry("resultType", "complete");
        assertThat(result.get("content")).isEqualTo(List.of(Map.of("type", "text", "text", "found 3")));
        assertThat(((Map<String, Object>) result.get("_meta")).get("io.modelcontextprotocol/serverInfo"))
                .isEqualTo(Map.of("name", "dvara-mcp-gateway", "version", "9.9.9"));
        assertThat(result).doesNotContainKeys("ttlMs", "cacheScope");
        verify(transport, never()).service(any(), any());

        // The same governed request a handshake revision builds, with the client's own description for the audit.
        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getWorkspaceId()).isEqualTo("ws-1");
        assertThat(governed.getValue().getApiKey()).isEqualTo("dvara_key");
        assertThat(governed.getValue().getServerId()).isEqualTo("github");
        assertThat(governed.getValue().getToolName()).isEqualTo("search");
        assertThat(governed.getValue().getMcpProtocolVersion()).isEqualTo(V);
        assertThat(governed.getValue().getMcpClientName()).isEqualTo("claude-code");
        assertThat(governed.getValue().getMcpClientVersion()).isEqualTo("3.0");
    }

    /** A governance refusal is still a refusal on 2026-07-28, with the gateway's code. */
    @Test
    @SuppressWarnings("unchecked")
    void aCallTheChainRefusesIsRefused() throws Exception {
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(403)
                .errorCode("MCP_POLICY_DENIED").errorMessage("Denied by policy").build());

        MockHttpServletResponse response = toolCall(2, "github__search", headers("tools/call", "github__search"));

        assertThat(error(response).get("code")).isEqualTo(-32001);
        assertThat((Map<String, Object>) error(response).get("data")).containsEntry("dvara_code", "MCP_POLICY_DENIED");
        assertThat(answer(response).get("id")).isEqualTo(2);
    }

    /** {@code tools/list} is cacheable: it carries the gateway's own, conservative, caching hints. */
    @Test
    @SuppressWarnings("unchecked")
    void aToolListCarriesCachingHints() throws Exception {
        MockHttpServletResponse response = post(body(3, "tools/list", Map.of("_meta", meta())),
                headers("tools/list", null));

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> result = result(response);
        assertThat(result).containsEntry("resultType", "complete").containsEntry("ttlMs", 0)
                .containsEntry("cacheScope", "private");
        assertThat((List<Map<String, Object>>) result.get("tools")).extracting(t -> t.get("name"))
                .containsExactly("github__search");
    }

    @Test
    @SuppressWarnings("unchecked")
    void discoveryNamesTheStatelessRevisionFirstAndCarriesCachingHints() throws Exception {
        MockHttpServletResponse response = post(body("d-1", "server/discover", Map.of("_meta", meta())),
                headers("server/discover", null));

        Map<String, Object> result = result(response);
        assertThat(result.get("supportedVersions")).isEqualTo(List.of(V, "2025-11-25", "2025-06-18"));
        assertThat((Map<String, Object>) result.get("capabilities")).containsKeys("tools", "resources", "prompts");
        assertThat(result).containsEntry("ttlMs", 0).containsEntry("cacheScope", "private");
        assertThat(((Map<String, Object>) result.get("_meta")).get("io.modelcontextprotocol/serverInfo"))
                .isEqualTo(Map.of("name", "dvara-mcp-gateway", "version", "9.9.9"));
    }

    // --- the gateway's cache policy ----------------------------------------------------------------------------

    /** The tool list is the gateway's own: fresh for no longer than a subscription takes to report a change. */
    @Test
    void withThePolicyAToolListIsFreshForThePollInterval() throws Exception {
        servlet.setCachePolicy(new McpCachePolicy(java.time.Duration.ofSeconds(30), java.time.Duration.ofSeconds(15)));

        Map<String, Object> result = result(post(body(3, "tools/list", Map.of("_meta", meta())),
                headers("tools/list", null)));

        assertThat(result).containsEntry("ttlMs", 15_000).containsEntry("cacheScope", "private");
    }

    /**
     * An upstream's hostile hints never reach the caller. Its 30-day {@code ttlMs} is cut to the ceiling, and its
     * {@code cacheScope} never widens the gateway's: the list was filtered for this workspace, so it is private.
     */
    @Test
    @SuppressWarnings("unchecked")
    void anUpstreamsHostileHintsAreCutAndNeverWidened() throws Exception {
        servlet.setCachePolicy(new McpCachePolicy(java.time.Duration.ofSeconds(15), null));
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("prompts", List.of(Map.of("name", "greet"))))
                .upstreamTtlMs(2_592_000_000L).upstreamCacheScope("public").build());

        Map<String, Object> result = result(post(body(4, "prompts/list", Map.of("_meta", meta())),
                headers("prompts/list", null)));

        assertThat(result).containsEntry("ttlMs", 15_000).containsEntry("cacheScope", "private");
        assertThat((List<Map<String, Object>>) result.get("prompts")).extracting(p -> p.get("name"))
                .containsExactly("github__greet");
    }

    /** A server that sent no {@code ttlMs} (a handshake-era server) makes the list stale at once. */
    @Test
    void anUpstreamListWithoutATtlIsStale() throws Exception {
        servlet.setCachePolicy(new McpCachePolicy(java.time.Duration.ofSeconds(15), null));
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("resources", List.of(Map.of("uri", "file:///a", "name", "a")))).build());

        Map<String, Object> result = result(post(body(5, "resources/list", Map.of("_meta", meta())),
                headers("resources/list", null)));

        assertThat(result).containsEntry("ttlMs", 0).containsEntry("cacheScope", "private");
    }

    /** A server that failed adds nothing to the list, so the list is not to be kept. */
    @Test
    void anUpstreamListWithAFailedServerIsStale() throws Exception {
        servlet.setCachePolicy(new McpCachePolicy(java.time.Duration.ofSeconds(15), null));
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(502)
                .errorCode("mcp_server_unavailable").errorMessage("down").build());

        Map<String, Object> result = result(post(body(6, "prompts/list", Map.of("_meta", meta())),
                headers("prompts/list", null)));

        assertThat(result).containsEntry("ttlMs", 0).containsEntry("prompts", List.of());
    }

    /** A resource read is fresh for the server's own {@code ttlMs} when it is under the ceiling. */
    @Test
    void aResourceReadGetsTheServersTtlUnderTheCeiling() throws Exception {
        servlet.setCachePolicy(new McpCachePolicy(java.time.Duration.ofSeconds(15), null));
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("contents", List.of(Map.of("uri", "file:///a", "text", "hi"))))
                .upstreamTtlMs(5_000L).upstreamCacheScope("private").build());
        String uri = NamespacedResourceUri.wrap("github", "file:///a");

        Map<String, Object> result = result(post(body(7, "resources/read", Map.of("uri", uri, "_meta", meta())),
                headers("resources/read", uri)));

        assertThat(result).containsEntry("ttlMs", 5_000).containsEntry("cacheScope", "private");
    }

    /** {@code clientInfo} is a SHOULD: a request without it is served. */
    @Test
    void aRequestWithoutClientInfoIsServed() throws Exception {
        Map<String, Object> meta = meta();
        meta.remove("io.modelcontextprotocol/clientInfo");

        MockHttpServletResponse response = post(body(4, "server/discover", Map.of("_meta", meta)),
                headers("server/discover", null));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(result(response)).containsKey("supportedVersions");
    }

    /** Success postcondition: nothing one pod holds is needed by the next request, which another pod serves. */
    @Test
    void consecutiveRequestsAreServedByDifferentPodsAlike() throws Exception {
        NativeMcpServlet other = pod();

        MockHttpServletResponse listed = post(servlet, body(5, "tools/list", Map.of("_meta", meta())),
                headers("tools/list", null));
        MockHttpServletResponse called = post(other, body(6, "tools/call", new LinkedHashMap<>(Map.of(
                "name", "github__search", "arguments", Map.of("q", "x"), "_meta", meta()))),
                headers("tools/call", "github__search"));
        MockHttpServletResponse listedAgain = post(other, body(5, "tools/list", Map.of("_meta", meta())),
                headers("tools/list", null));

        assertThat(called.getStatus()).isEqualTo(200);
        assertThat(result(called)).containsEntry("resultType", "complete");
        assertThat(listedAgain.getContentAsString()).isEqualTo(listed.getContentAsString());
    }

    /** A server's input_required answer (MRTR) goes back whole, and is not cacheable. */
    @Test
    void anInputRequiredResultIsPassedThroughWhole() throws Exception {
        Map<String, Object> inputRequired = new LinkedHashMap<>();
        inputRequired.put("resultType", "input_required");
        inputRequired.put("inputRequests", Map.of("q1", Map.of("method", "elicitation/create",
                "params", Map.of("message", "Which repo?"))));
        inputRequired.put("requestState", "opaque-state");
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200).body(inputRequired).build());

        Map<String, Object> result = result(toolCall(7, "github__search", headers("tools/call", "github__search")));

        assertThat(result).containsEntry("resultType", "input_required").containsEntry("requestState", "opaque-state")
                .containsKey("inputRequests").doesNotContainKeys("ttlMs", "cacheScope", "content");
    }

    /**
     * An MRTR retry's inputResponses and requestState reach the governed request unchanged, so the connector
     * can send them on, and a 2026-07-28 call may carry a round trip back (McpInputRequestFilter governs it).
     */
    @Test
    void anMrtrRetryCarriesItsInputResponsesAndStateIntoTheGovernedRequest() throws Exception {
        Map<String, Object> params = new LinkedHashMap<>(Map.of("name", "github__search", "arguments", Map.of(),
                "inputResponses", Map.of("q1", Map.of("action", "accept", "content", Map.of("repo", "dvara"))),
                "requestState", "opaque-state", "_meta", meta()));

        post(body(8, "tools/call", params), headers("tools/call", "github__search"));

        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getBody()).containsEntry("requestState", "opaque-state")
                .containsEntry("inputResponses", params.get("inputResponses"))
                .doesNotContainKey("_meta");
        assertThat(governed.getValue().isInputRequestsRelayable()).isTrue();
    }

    /**
     * A server may answer {@code resources/read} and {@code prompts/get} with input requests too. The result
     * goes back whole, with no {@code ttlMs} or {@code contents} added, and the call was marked as one that can carry
     * a round trip, so McpInputRequestFilter governs it.
     */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("readAndPrompt")
    void aReadOrPromptsInputRequiredResultIsPassedThroughWhole(String method, String name, Map<String, Object> params)
            throws Exception {
        servlet.setCachePolicy(new McpCachePolicy(java.time.Duration.ofSeconds(15), null));
        Map<String, Object> inputRequired = new LinkedHashMap<>();
        inputRequired.put("resultType", "input_required");
        inputRequired.put("inputRequests", Map.of("q1", Map.of("method", "elicitation/create",
                "params", Map.of("message", "Which branch?"))));
        inputRequired.put("requestState", "opaque-state");
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200).body(inputRequired)
                .upstreamTtlMs(5_000L).build());
        Map<String, Object> call = new LinkedHashMap<>(params);
        call.put("_meta", meta());

        Map<String, Object> result = result(post(body(9, method, call), headers(method, name)));

        assertThat(result).containsEntry("resultType", "input_required").containsEntry("requestState", "opaque-state")
                .containsEntry("inputRequests", inputRequired.get("inputRequests"))
                .doesNotContainKeys("ttlMs", "cacheScope", "contents", "messages");
        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getOperation()).isEqualTo(method);
        assertThat(governed.getValue().isInputRequestsRelayable()).isTrue();
    }

    /**
     * A {@code resources/read} or {@code prompts/get} retry carries its inputResponses and requestState into
     * the governed request unchanged, beside the server's own URI or prompt name, never the caller's _meta.
     */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("readAndPrompt")
    void aReadOrPromptRetryCarriesItsInputResponsesAndStateIntoTheGovernedRequest(String method, String name,
            Map<String, Object> params) throws Exception {
        Map<String, Object> retry = new LinkedHashMap<>(params);
        Map<String, Object> responses = Map.of("q1", Map.of("action", "accept", "content", Map.of("branch", "main")));
        retry.put("inputResponses", responses);
        retry.put("requestState", "opaque-state");
        retry.put("_meta", meta());
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200).body(Map.of(
                "contents", List.of(), "messages", List.of())).build());

        MockHttpServletResponse response = post(body(10, method, retry), headers(method, name));

        assertThat(response.getStatus()).isEqualTo(200);
        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getServerId()).isEqualTo("github");
        assertThat(governed.getValue().getBody()).containsEntry("requestState", "opaque-state")
                .containsEntry("inputResponses", responses).doesNotContainKey("_meta")
                .containsAnyOf(Map.entry("uri", "file:///a"), Map.entry("name", "review"));
        assertThat(governed.getValue().isInputRequestsRelayable()).isTrue();
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> readAndPrompt() {
        String uri = NamespacedResourceUri.wrap("github", "file:///a");
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("resources/read", uri, Map.of("uri", uri)),
                org.junit.jupiter.params.provider.Arguments.of("prompts/get", "github__review",
                        Map.of("name", "github__review", "arguments", Map.of("pr", "7"))));
    }

    /** A tool call that asked for progress is an event stream; its last event is the shaped answer. */
    @Test
    void aStreamedToolCallEndsWithTheShapedAnswer() throws Exception {
        Map<String, Object> meta = meta();
        meta.put("progressToken", "p-1");

        MockHttpServletResponse response = post(body(8, "tools/call", new LinkedHashMap<>(Map.of(
                "name", "github__search", "arguments", Map.of(), "_meta", meta))), headers("tools/call", "github__search"));

        assertThat(response.getContentType()).startsWith("text/event-stream");
        String last = response.getContentAsString().strip().lines().reduce((a, b) -> b).orElseThrow();
        assertThat(last).startsWith("data: ").contains("\"resultType\":\"complete\"")
                .contains("io.modelcontextprotocol/serverInfo");
    }

    // --- per-request _meta -----------------------------------------------------------------------------------------

    @Test
    void aRequestWithNoMetaIsInvalidParams() throws Exception {
        MockHttpServletResponse response = post(body(101, "server/discover", Map.of()),
                headers("server/discover", null));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32602);
        assertThat(answer(response).get("id")).isEqualTo(101);
        verify(gateway, never()).execute(any());
    }

    @Test
    void aRequestWhoseMetaLacksTheVersionIsInvalidParams() throws Exception {
        Map<String, Object> meta = meta();
        meta.remove("io.modelcontextprotocol/protocolVersion");

        MockHttpServletResponse response = post(body(102, "server/discover", Map.of("_meta", meta)),
                headers("server/discover", null));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32602);
        assertThat(error(response).get("message").toString()).contains("io.modelcontextprotocol/protocolVersion");
    }

    @Test
    void aToolCallWhoseMetaLacksClientCapabilitiesIsInvalidParamsAndNeverRuns() throws Exception {
        Map<String, Object> meta = meta();
        meta.remove("io.modelcontextprotocol/clientCapabilities");

        MockHttpServletResponse response = post(body(104, "tools/call", new LinkedHashMap<>(Map.of(
                "name", "github__search", "arguments", Map.of(), "_meta", meta))),
                headers("tools/call", "github__search"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32602);
        verify(gateway, never()).execute(any());
    }

    // --- headers and versions --------------------------------------------------------------------------------------

    /** A body that names 2026-07-28 must say so on the header too: load balancers route on it. */
    @Test
    void aStatelessRequestWithoutTheVersionHeaderIsAHeaderMismatch() throws Exception {
        MockHttpServletResponse response = toolCall(201, "github__search",
                Map.of("Mcp-Method", "tools/call", "Mcp-Name", "github__search"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32020);
        assertThat(error(response).get("message").toString()).contains("MCP-Protocol-Version");
        verify(gateway, never()).execute(any());
    }

    @Test
    void aStatelessRequestWithoutMcpMethodIsAHeaderMismatch() throws Exception {
        MockHttpServletResponse response = toolCall(202, "github__search",
                Map.of("MCP-Protocol-Version", V, "Mcp-Name", "github__search"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32020);
        assertThat(error(response).get("message").toString()).contains("Mcp-Method");
    }

    @Test
    void aStatelessToolCallWithoutMcpNameIsAHeaderMismatch() throws Exception {
        MockHttpServletResponse response = toolCall(203, "github__search", headers("tools/call", null));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32020);
        assertThat(error(response).get("message").toString()).contains("Mcp-Name");
        verify(gateway, never()).execute(any());
    }

    /** Header and body disagree; neither is believed. */
    @Test
    void aVersionHeaderThatDisagreesWithMetaIsAHeaderMismatch() throws Exception {
        Map<String, Object> meta = meta();
        meta.put("io.modelcontextprotocol/protocolVersion", "v999.0.0");

        MockHttpServletResponse response = post(body(302, "server/discover", Map.of("_meta", meta)),
                headers("server/discover", null));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32020);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anUnsupportedVersionIsMcpsUnsupportedProtocolVersionError() throws Exception {
        Map<String, Object> meta = meta();
        meta.put("io.modelcontextprotocol/protocolVersion", "v999.0.0");
        Map<String, String> headers = headers("server/discover", null);
        headers.put("MCP-Protocol-Version", "v999.0.0");

        MockHttpServletResponse response = post(body(301, "server/discover", Map.of("_meta", meta)), headers);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32022);
        assertThat((Map<String, Object>) error(response).get("data"))
                .containsEntry("supported", List.of(V, "2025-11-25", "2025-06-18"))
                .containsEntry("requested", "v999.0.0");
        assertThat(answer(response).get("id")).isEqualTo(301);
    }

    /** {@code Mcp-Name} in MCP's Base64 form is decoded before it is used and compared. */
    @Test
    void aBase64McpNameIsDecodedBeforeItIsCompared() throws Exception {
        String encoded = "=?base64?" + Base64.getEncoder()
                .encodeToString("github__search".getBytes(StandardCharsets.UTF_8)) + "?=";

        MockHttpServletResponse served = toolCall(401, "github__search", headers("tools/call", encoded));
        assertThat(served.getStatus()).isEqualTo(200);
        assertThat(result(served)).containsEntry("resultType", "complete");

        String other = "=?base64?" + Base64.getEncoder()
                .encodeToString("github__delete".getBytes(StandardCharsets.UTF_8)) + "?=";
        MockHttpServletResponse refused = toolCall(402, "github__search", headers("tools/call", other));
        assertThat(refused.getStatus()).isEqualTo(400);
        assertThat(error(refused).get("code")).isEqualTo(-32020);

        MockHttpServletResponse invalid = toolCall(403, "github__search", headers("tools/call", "=?base64?%%%?="));
        assertThat(invalid.getStatus()).isEqualTo(400);
        assertThat(error(invalid).get("code")).isEqualTo(-32020);
    }

    // --- methods the revision does not have ------------------------------------------------------------------------

    /** The methods 2026-07-28 removed, one it has that the gateway does not offer, and an unknown one. */
    @ParameterizedTest
    @ValueSource(strings = {"initialize", "ping", "logging/setLevel", "resources/subscribe", "resources/unsubscribe",
            "subscriptions/listen", "unknown/method"})
    void aMethodNotServedOnTheRevisionIsNotFoundWith404(String method) throws Exception {
        MockHttpServletResponse response = post(body(500, method, Map.of("_meta", meta())), headers(method, null));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(error(response).get("code")).isEqualTo(-32601);
        assertThat(answer(response).get("id")).isEqualTo(500);
        verify(transport, never()).service(any(), any());
    }

    // --- error codes the revision forbids --------------------------------------------------------------------------

    @Test
    void aResourceThatDoesNotExistIsInvalidParamsNotTheOldCode() throws Exception {
        MockHttpServletResponse response = post(body(601, "resources/read", Map.of("uri", "file:///x",
                "_meta", meta())), headers("resources/read", "file:///x"));

        assertThat(error(response).get("code")).isEqualTo(-32602);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anApprovalTimeoutIsNotSentWithTheForbiddenCode() throws Exception {
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(408)
                .errorCode("MCP_APPROVAL_TIMEOUT").errorMessage("No decision in time").build());

        MockHttpServletResponse response = toolCall(602, "github__search", headers("tools/call", "github__search"));

        assertThat(error(response).get("code")).isEqualTo(-32000);
        assertThat((Map<String, Object>) error(response).get("data"))
                .containsEntry("dvara_code", "MCP_APPROVAL_TIMEOUT");
    }

    // --- Mcp-Param-* headers against the tool's input schema ----------------------------------------------

    /** A call to {@code github__query} with these arguments and these {@code Mcp-Param-*} headers. */
    private MockHttpServletResponse queryCall(Object id, Map<String, Object> arguments, Map<String, String> params)
            throws Exception {
        withQueryTool();
        Map<String, String> headers = headers("tools/call", "github__query");
        headers.putAll(params);
        return post(body(id, "tools/call", new LinkedHashMap<>(Map.of("name", "github__query",
                "arguments", arguments, "_meta", meta()))), headers);
    }

    /** The workspace's server, with {@code query} in its synced catalog beside {@code search}. */
    private void withQueryTool() {
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(McpServer.builder().serverId("github")
                .workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .toolCatalog(List.of(McpToolDefinition.builder().name("search").inputSchema(Map.of("type", "object"))
                        .build(), McpToolDefinition.builder().name("query").inputSchema(QUERY_SCHEMA).build()))
                .build()));
    }

    private void assertParamRefusal(MockHttpServletResponse response, String header) throws Exception {
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32020);
        assertThat(error(response).get("message").toString()).contains(header);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) error(response).get("data");
        assertThat(data).containsEntry("dvara_code", "MCP_PARAM_HEADER_MISMATCH");
        verify(gateway, never()).execute(any());
    }

    /** Main success scenario: every mirrored value agrees with the body, so the call is governed as usual. */
    @Test
    void aToolCallWhoseParamHeadersMatchTheBodyIsServed() throws Exception {
        MockHttpServletResponse response = queryCall(701, Map.of("region", "us-west1", "limit", 42,
                "target", Map.of("tenant", "acme"), "sql", "select 1"),
                Map.of("Mcp-Param-Region", "us-west1", "Mcp-Param-Limit", "42", "Mcp-Param-Tenant", "acme"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(result(response)).containsEntry("resultType", "complete");
        verify(gateway).execute(any());
    }

    /** Header names ignore case; a Base64 value is decoded first; an integer is compared as a number. */
    @Test
    void aParamHeaderIsMatchedByNameIgnoringCaseAfterDecodingAndNumerically() throws Exception {
        String encoded = "=?base64?" + Base64.getEncoder()
                .encodeToString("Hello, 世界".getBytes(StandardCharsets.UTF_8)) + "?=";

        MockHttpServletResponse response = queryCall(702, Map.of("region", "Hello, 世界", "limit", 42),
                Map.of("mcp-param-region", encoded, "MCP-PARAM-LIMIT", "42.0"));

        assertThat(response.getStatus()).isEqualTo(200);
        verify(gateway).execute(any());
    }

    /** "Client omits header but value is in body": the server MUST reject the request. */
    @Test
    void aParamHeaderThatIsMissingWhileTheBodyHasTheValueIsRefused() throws Exception {
        assertParamRefusal(queryCall(703, Map.of("region", "us-west1"), Map.of()), "Mcp-Param-Region");
    }

    /** A nested parameter is mirrored too, so its header is required as well. */
    @Test
    void aMissingHeaderForANestedParameterIsRefused() throws Exception {
        assertParamRefusal(queryCall(704, Map.of("target", Map.of("tenant", "acme")), Map.of()), "Mcp-Param-Tenant");
    }

    @Test
    void aParamHeaderThatDisagreesWithTheBodyIsRefused() throws Exception {
        assertParamRefusal(queryCall(705, Map.of("region", "us-west1"), Map.of("Mcp-Param-Region", "eu-west1")),
                "Mcp-Param-Region");
    }

    @Test
    void anIntegerHeaderThatIsNotTheSameNumberIsRefused() throws Exception {
        assertParamRefusal(queryCall(706, Map.of("limit", 42), Map.of("Mcp-Param-Limit", "43")), "Mcp-Param-Limit");
    }

    /** The conformance suite's cases: bad padding and non-alphabet characters are refused, not decoded leniently. */
    @Test
    void anInvalidBase64ParamHeaderIsRefused() throws Exception {
        assertParamRefusal(queryCall(707, Map.of("region", "Hello"), Map.of("Mcp-Param-Region", "=?base64?SGVsbG8?=")),
                "Mcp-Param-Region");
        assertParamRefusal(queryCall(708, Map.of("region", "Hello"),
                Map.of("Mcp-Param-Region", "=?base64?SGVs!!!bG8=?=")), "Mcp-Param-Region");
    }

    /** A value without both markers is literal, not Base64. */
    @Test
    void aValueWithoutBothBase64MarkersIsTakenLiterally() throws Exception {
        MockHttpServletResponse response = queryCall(709, Map.of("region", "=?base64?SGVsbG8="),
                Map.of("Mcp-Param-Region", "=?base64?SGVsbG8="));

        assertThat(response.getStatus()).isEqualTo(200);
    }

    /** A plain value a header may not carry (here, not ASCII) must have been Base64-encoded. */
    @Test
    void aParamHeaderWithCharactersAHeaderMayNotCarryIsRefused() throws Exception {
        assertParamRefusal(queryCall(710, Map.of("region", "café"), Map.of("Mcp-Param-Region", "café")),
                "Mcp-Param-Region");
    }

    /** A value that is absent or null expects no header; one sent anyway would say what the body does not. */
    @Test
    void aNullOrAbsentValueExpectsNoHeaderAndRefusesOneThatIsSent() throws Exception {
        Map<String, Object> nullRegion = new LinkedHashMap<>();
        nullRegion.put("region", null);
        nullRegion.put("sql", "select 1");
        MockHttpServletResponse served = queryCall(711, nullRegion, Map.of());
        assertThat(served.getStatus()).isEqualTo(200);

        org.mockito.Mockito.clearInvocations(gateway);
        assertParamRefusal(queryCall(712, Map.of("sql", "select 1"), Map.of("Mcp-Param-Region", "us-west1")),
                "Mcp-Param-Region");
    }

    /** A header no parameter is marked for is ignored, as the specification says of one a server does not know. */
    @Test
    void aParamHeaderTheSchemaDoesNotMarkIsIgnored() throws Exception {
        MockHttpServletResponse response = queryCall(713, Map.of("sql", "select 1"),
                Map.of("Mcp-Param-Sql", "something else"));

        assertThat(response.getStatus()).isEqualTo(200);
    }

    /** On a handshake revision the headers are optional: one that is absent is not required, one that is sent is checked. */
    @Test
    void onAHandshakeRevisionOnlyAParamHeaderThatIsSentIsChecked() throws Exception {
        withQueryTool();
        String call = "{\"jsonrpc\":\"2.0\",\"id\":714,\"method\":\"tools/call\",\"params\":{\"name\":"
                + "\"github__query\",\"arguments\":{\"region\":\"us-west1\"}}}";
        post(call, Map.of("MCP-Protocol-Version", "2025-11-25", "Mcp-Method", "tools/call",
                "Mcp-Name", "github__query"));
        verify(transport).service(any(), any());

        MockHttpServletResponse refused = post(call, Map.of("MCP-Protocol-Version", "2025-11-25",
                "Mcp-Method", "tools/call", "Mcp-Name", "github__query", "Mcp-Param-Region", "eu-west1"));
        assertThat(refused.getStatus()).isEqualTo(400);
        assertThat(error(refused).get("code")).isEqualTo(-32020);
        verify(transport, org.mockito.Mockito.times(1)).service(any(), any());
    }

    // --- the handshake revisions are untouched ---------------------------------------------------------------------

    /** Dual era: an initialize from an older client still opens a handshake revision through the SDK transport. */
    @Test
    void anOlderClientsInitializeStillGoesToTheTransport() throws Exception {
        post(body(0, "initialize", Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "old", "version", "1"))), Map.of());

        verify(transport).service(any(), any());
    }

    @Test
    void aRequestOnAHandshakeRevisionStillGoesToTheTransport() throws Exception {
        post(body(9, "tools/list", null), Map.of("MCP-Protocol-Version", "2025-11-25", "Mcp-Method", "tools/list"));

        verify(transport).service(any(), any());
    }
}
