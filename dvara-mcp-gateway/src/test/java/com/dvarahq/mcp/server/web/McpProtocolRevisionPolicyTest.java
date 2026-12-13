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

import com.dvarahq.core.audit.AuditEvent;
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
import com.dvarahq.mcp.core.filter.McpToolInputSchemaFilter;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import io.micrometer.core.instrument.Counter;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The revision policy on {@code /mcp}. The gateway serves {@code 2026-07-28}, {@code 2025-11-25} and
 * {@code 2025-06-18} side by side; each request is classified (header, then {@code _meta}, then the handshake); a
 * request that names no revision gets the one the older revisions say to assume; only a revision the gateway does not
 * serve is refused, with MCP's typed error; and every request is counted by revision.
 *
 * <p>Requests go through the real servlet, header gate, SDK stateless transport and handler, with only the governed
 * chain mocked, so a handshake revision is served by the same SDK path a client reaches.
 */
class McpProtocolRevisionPolicyTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();
    private static final String MODERN = "2026-07-28";

    private McpServerRepository servers;
    private McpGatewayService gateway;
    private AuditWriter audit;
    private SimpleMeterRegistry meters;
    private NativeMcpServlet servlet;

    @BeforeEach
    void setUp() throws Exception {
        servers = mock(McpServerRepository.class);
        gateway = mock(McpGatewayService.class);
        audit = mock(AuditWriter.class);
        meters = new SimpleMeterRegistry();
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(McpServer.builder().serverId("github")
                .workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .toolCatalog(List.of(McpToolDefinition.builder().name("search").description("Search code")
                        .inputSchema(Map.of("type", "object")).build()))
                .build()));
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "found 3")))).build());
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(any(), any())).thenReturn(GuardrailScanResult.EMPTY);
        DvaraNativeMcpHandler handler = new DvaraNativeMcpHandler(servers, gateway, guardrail, JSON,
                mock(VirtualMcpResolver.class), "9.9.9");
        // The SDK transport as the gateway builds it, so a handshake revision is really served, not mocked.
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .jsonMapper(JSON)
                .messageEndpoint("/mcp")
                .contextExtractor(request -> NativeMcpServerConfiguration.transportContext(request, null))
                .build();
        transport.setMcpHandler(handler);
        servlet = new NativeMcpServlet(transport, handler, JSON, 1024 * 1024);
        servlet.setHeaderGate(new McpHeaderGate(servers, mock(VirtualMcpResolver.class), audit, meters));
        servlet.setMeterRegistry(meters);
    }

    // --- helpers ----------------------------------------------------------------------------------------------------

    private static Map<String, Object> modernMeta(String version) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("io.modelcontextprotocol/protocolVersion", version);
        meta.put("io.modelcontextprotocol/clientCapabilities", Map.of());
        return meta;
    }

    private static String body(String method, Map<String, Object> params) throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", 7);
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        return JSON.writeValueAsString(message);
    }

    /**
     * What a client on {@code revision} sends: a 2026-07-28 client the three headers and {@code _meta}; an older client
     * only the version header, since the other two are optional before 2026-07-28. {@code null} sends no version.
     */
    private MockHttpServletResponse send(String revision, String method, Map<String, Object> params,
                                         String name) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        Map<String, Object> withMeta = params != null ? new LinkedHashMap<>(params) : new LinkedHashMap<>();
        if (revision != null) {
            headers.put("MCP-Protocol-Version", revision);
        }
        if (MODERN.equals(revision)) {
            headers.put("Mcp-Method", method);
            if (name != null) {
                headers.put("Mcp-Name", name);
            }
            withMeta.put("_meta", modernMeta(revision));
        }
        return post(body(method, withMeta.isEmpty() ? null : withMeta), headers);
    }

    private MockHttpServletResponse post(String body, Map<String, String> headers) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Accept", "application/json, text/event-stream");
        headers.forEach(request::addHeader);
        request.setAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR, "ws-1");
        request.setAttribute(NativeMcpEndpointFilter.RAW_KEY_ATTR, "dvara_key");
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, List.of());
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        return response;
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

    private double counted(String tag) {
        Counter counter = meters.find(McpProtocolRevisions.METRIC).tag("revision", tag).counter();
        return counter == null ? 0 : counter.count();
    }

    private McpRequest governed() {
        ArgumentCaptor<McpRequest> captor = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(captor.capture());
        return captor.getValue();
    }

    // --- the guard: every supported revision keeps working ----------------------------------------------------------

    /**
     * The three revisions are served. The list is pinned here on purpose, not read from the code: if a
     * revision drops out of the supported list, or stops answering, this fails. Dropping one is a decision for its own
     * issue, not a side effect.
     */
    @Test
    void theSupportedRevisionsAreExactlyTheThreeServed() {
        assertThat(McpProtocolRevisions.SUPPORTED).containsExactly("2026-07-28", "2025-11-25", "2025-06-18");
        assertThat(McpHeaderGate.ACCEPTED_VERSIONS).containsExactly("2026-07-28", "2025-11-25", "2025-06-18");
    }

    @ParameterizedTest(name = "tools/list on {0}")
    @ValueSource(strings = {"2026-07-28", "2025-11-25", "2025-06-18"})
    @SuppressWarnings("unchecked")
    void everySupportedRevisionListsTools(String revision) throws Exception {
        MockHttpServletResponse response = send(revision, "tools/list", null, null);

        assertThat(response.getStatus()).as("%s: %s", revision, response.getContentAsString()).isEqualTo(200);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) result(response).get("tools");
        assertThat(tools).extracting(t -> t.get("name")).containsExactly("github__search");
        assertThat(counted(revision)).isEqualTo(1);
    }

    /** The same governance on every revision: a tool call runs through the governed chain on each. */
    @ParameterizedTest(name = "tools/call on {0}")
    @ValueSource(strings = {"2026-07-28", "2025-11-25", "2025-06-18"})
    @SuppressWarnings("unchecked")
    void everySupportedRevisionCallsAToolThroughTheGovernedChain(String revision) throws Exception {
        MockHttpServletResponse response = send(revision, "tools/call",
                Map.of("name", "github__search", "arguments", Map.of("q", "x")), "github__search");

        assertThat(response.getStatus()).as("%s: %s", revision, response.getContentAsString()).isEqualTo(200);
        assertThat(result(response).get("content")).isEqualTo(List.of(Map.of("type", "text", "text", "found 3")));
        McpRequest governed = governed();
        assertThat(governed.getWorkspaceId()).isEqualTo("ws-1");
        assertThat(governed.getToolName()).isEqualTo("search");
        assertThat(governed.getMcpProtocolVersion()).isEqualTo(revision);
        assertThat(governed.getMcpProtocolVersionSource()).isEqualTo("header");
    }

    /** A3 and the handshake rule: an older client's initialize agrees its own revision. */
    @ParameterizedTest(name = "initialize on {0}")
    @ValueSource(strings = {"2025-11-25", "2025-06-18"})
    void aHandshakeRevisionIsAgreedAsAsked(String revision) throws Exception {
        MockHttpServletResponse response = post(body("initialize", Map.of("protocolVersion", revision,
                "capabilities", Map.of(), "clientInfo", Map.of("name", "old", "version", "1"))), Map.of());

        assertThat(result(response)).containsEntry("protocolVersion", revision);
        assertThat(counted(revision)).isEqualTo(1);
    }

    // --- classification ---------------------------------------------------------------------------------------------

    @Test
    void theHeaderIsReadFirstThenMetaThenTheHandshakeElseNone() {
        Map<String, Object> meta = Map.of("_meta", Map.of("io.modelcontextprotocol/protocolVersion", "2025-06-18"));

        assertThat(McpProtocolRevisions.classify("2025-11-25", "tools/list", meta))
                .isEqualTo(new McpProtocolRevisions.Classification("2025-11-25", McpProtocolRevisions.Source.HEADER));
        assertThat(McpProtocolRevisions.classify(null, "tools/list", meta))
                .isEqualTo(new McpProtocolRevisions.Classification("2025-06-18", McpProtocolRevisions.Source.META));
        assertThat(McpProtocolRevisions.classify("  ", "tools/list", Map.of()))
                .isEqualTo(new McpProtocolRevisions.Classification(null, McpProtocolRevisions.Source.NONE));
        assertThat(McpProtocolRevisions.classify(null, "initialize", Map.of("protocolVersion", "2025-06-18")))
                .isEqualTo(new McpProtocolRevisions.Classification("2025-06-18",
                        McpProtocolRevisions.Source.INITIALIZE));
    }

    /** The initialize rule: echo a handshake revision; anything else, blank included, gets the newest one. */
    @Test
    void initializeAgreesTheNewestHandshakeRevisionForAnythingItDoesNotServe() {
        assertThat(McpProtocolRevisions.negotiate("2025-06-18")).isEqualTo("2025-06-18");
        assertThat(McpProtocolRevisions.negotiate("2025-11-25")).isEqualTo("2025-11-25");
        assertThat(McpProtocolRevisions.negotiate(null)).isEqualTo("2025-11-25");
        assertThat(McpProtocolRevisions.negotiate("")).isEqualTo("2025-11-25");
        assertThat(McpProtocolRevisions.negotiate("2024-11-05")).isEqualTo("2025-11-25");
        assertThat(McpProtocolRevisions.negotiate("2026-07-28")).as("no handshake on 2026-07-28")
                .isEqualTo("2025-11-25");
    }

    @Test
    void theMetricTagIsARevisionNoneOrUnsupportedNeverWhatTheCallerSent() {
        assertThat(new McpProtocolRevisions.Classification("2025-06-18", McpProtocolRevisions.Source.HEADER).tag())
                .isEqualTo("2025-06-18");
        assertThat(new McpProtocolRevisions.Classification(null, McpProtocolRevisions.Source.NONE).tag())
                .isEqualTo("none");
        assertThat(new McpProtocolRevisions.Classification("x".repeat(200), McpProtocolRevisions.Source.META).tag())
                .isEqualTo("unsupported");
    }

    // --- A1: no revision named --------------------------------------------------------------------------------------

    /**
     * A request with no header and no {@code _meta} is served on the handshake path, counted as {@code none} and
     * recorded as such.
     */
    @Test
    void aRequestThatNamesNoRevisionIsServedCountedAndRecordedAsNone() throws Exception {
        MockHttpServletResponse response = send(null, "tools/call",
                Map.of("name", "github__search", "arguments", Map.of("q", "x")), null);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(result(response).get("content")).isEqualTo(List.of(Map.of("type", "text", "text", "found 3")));
        assertThat(governed().getMcpProtocolVersion()).isNull();
        assertThat(governed().getMcpProtocolVersionSource()).isEqualTo("none");
        assertThat(counted("none")).isEqualTo(1);
    }

    /**
     * The default is the one the handshake revisions give, 2025-03-26, and its rule applies where the
     * gateway's answer differs by revision: invalid tool arguments are a JSON-RPC error. On 2025-11-25 they are a
     * tool result; a request that named nothing was once answered that way too.
     */
    @Test
    void aRequestThatNamesNoRevisionGetsInvalidArgumentsAsAProtocolErrorAsTheAssumedRevisionSays() throws Exception {
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(400)
                .errorCode(McpToolInputSchemaFilter.ARGS_INVALID).errorMessage("Argument 'q' must be a string")
                .body(Map.of()).build());

        Map<String, Object> none = error(send(null, "tools/call",
                Map.of("name", "github__search", "arguments", Map.of("q", 1)), null));
        assertThat(none.get("code")).isEqualTo(-32602);
        assertThat(String.valueOf(none.get("message"))).contains("'q'");

        reset(gateway);
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(400)
                .errorCode(McpToolInputSchemaFilter.ARGS_INVALID).errorMessage("Argument 'q' must be a string")
                .body(Map.of()).build());
        Map<String, Object> newer = result(send("2025-11-25", "tools/call",
                Map.of("name", "github__search", "arguments", Map.of("q", 1)), null));
        assertThat(newer).containsEntry("isError", true);
    }

    /** A1 for the handshake: a blank initialize version is agreed as the newest handshake revision, not refused. */
    @Test
    void anInitializeWithNoVersionIsAgreedAsTheNewestHandshakeRevision() throws Exception {
        MockHttpServletResponse response = post(body("initialize", Map.of("capabilities", Map.of(),
                "clientInfo", Map.of("name", "old", "version", "1"))), Map.of());

        assertThat(result(response)).containsEntry("protocolVersion", "2025-11-25");
        assertThat(counted("2025-11-25")).isEqualTo(1);
    }

    // --- A2, A3: a revision the gateway does not serve ---------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void anUnsupportedRevisionInTheHeaderIsRefusedWithTheTypedError() throws Exception {
        MockHttpServletResponse response = send("2099-01-01", "tools/list", null, null);

        assertThat(response.getStatus()).isEqualTo(400);
        Map<String, Object> error = error(response);
        assertThat(error.get("code")).isEqualTo(-32022);
        assertThat((Map<String, Object>) error.get("data"))
                .containsEntry("requested", "2099-01-01")
                .containsEntry("supported", List.of("2026-07-28", "2025-11-25", "2025-06-18"))
                .containsEntry("dvara_code", McpHeaderGate.VERSION_UNSUPPORTED);
        assertThat(counted("unsupported")).isEqualTo(1);
        assertThat(meters.find(McpProtocolRevisions.METRIC).tag("revision", "2099-01-01").counter()).isNull();
    }

    /**
     * A version named only in {@code _meta} is checked as the header is. It was once taken for a
     * 2026-07-28 request and refused for a missing header ({@code -32020}), which hid the reason.
     */
    @Test
    @SuppressWarnings("unchecked")
    void anUnsupportedRevisionInMetaIsRefusedWithTheTypedErrorAndRecorded() throws Exception {
        MockHttpServletResponse response = post(body("tools/list", Map.of("_meta", modernMeta("2099-01-01"))),
                Map.of());

        assertThat(response.getStatus()).isEqualTo(400);
        Map<String, Object> error = error(response);
        assertThat(error.get("code")).isEqualTo(-32022);
        assertThat(String.valueOf(error.get("message"))).contains("2099-01-01").contains("_meta");
        assertThat((Map<String, Object>) error.get("data")).containsEntry("requested", "2099-01-01")
                .containsEntry("supported", List.of("2026-07-28", "2025-11-25", "2025-06-18"));
        assertThat(answer(response).get("id")).isEqualTo(7);
        assertThat(counted("unsupported")).isEqualTo(1);
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(McpHeaderGate.REFUSED_EVENT);
        assertThat(event.getValue().payload()).containsEntry("reason", McpHeaderGate.VERSION_UNSUPPORTED)
                .containsEntry("mcp_protocol_version_requested", "2099-01-01");
    }

    /** An older client's handshake that asks for a revision the gateway does not serve is answered, not refused. */
    @Test
    void anInitializeForAnUnsupportedRevisionIsAnsweredWithTheNewestHandshakeRevision() throws Exception {
        MockHttpServletResponse response = post(body("initialize", Map.of("protocolVersion", "2024-11-05",
                "capabilities", Map.of(), "clientInfo", Map.of("name", "old", "version", "1"))), Map.of());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(result(response)).containsEntry("protocolVersion", "2025-11-25");
    }

    // --- the metric ------------------------------------------------------------------------------------------------

    @Test
    void eachRequestIsCountedOnceUnderItsRevision() throws Exception {
        send(MODERN, "tools/list", null, null);
        send(MODERN, "tools/list", null, null);
        send("2025-11-25", "tools/list", null, null);
        send("2025-06-18", "tools/list", null, null);
        send(null, "tools/list", null, null);
        send("1999-01-01", "tools/list", null, null);

        assertThat(counted(MODERN)).isEqualTo(2);
        assertThat(counted("2025-11-25")).isEqualTo(1);
        assertThat(counted("2025-06-18")).isEqualTo(1);
        assertThat(counted("none")).isEqualTo(1);
        assertThat(counted("unsupported")).isEqualTo(1);
        assertThat(meters.find(McpProtocolRevisions.METRIC).counters()).hasSize(5);
    }
}
