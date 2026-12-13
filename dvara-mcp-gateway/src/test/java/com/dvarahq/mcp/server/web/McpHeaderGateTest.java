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
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code Mcp-Method}, {@code Mcp-Name} and {@code MCP-Protocol-Version} on {@code /mcp}. What the headers
 * alone decide is refused before the body is read, so the arguments are never parsed; a header that disagrees with the
 * body is refused, whichever side names what; and a request without the headers is served as before.
 */
class McpHeaderGateTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private final HttpServletStatelessServerTransport transport = mock(HttpServletStatelessServerTransport.class);
    private final McpServerRepository servers = mock(McpServerRepository.class);
    private final VirtualMcpResolver virtualResolver = mock(VirtualMcpResolver.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private NativeMcpServlet servlet;

    @BeforeEach
    void setUp() {
        servlet = new NativeMcpServlet(transport, mock(DvaraNativeMcpHandler.class), JSON, 1024 * 1024);
        servlet.setHeaderGate(new McpHeaderGate(servers, virtualResolver, audit, meters));
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(
                McpServer.builder().serverId("github").workspaceId("ws-1").status(McpServerStatus.ACTIVE).build(),
                McpServer.builder().serverId("held").workspaceId("ws-1").status(McpServerStatus.QUARANTINED).build()));
    }

    private static String toolCall(String name) {
        return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name
                + "\",\"arguments\":{\"q\":\"x\"}}}";
    }

    /** A POST to /mcp from an authenticated key of ws-1, with the given headers and body. */
    private static MockHttpServletRequest post(String body, Map<String, String> headers, List<String> scopes) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        headers.forEach(request::addHeader);
        request.setAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR, "ws-1");
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, scopes);
        return request;
    }

    /** A POST whose body fails the test if any of it is read. */
    private static MockHttpServletRequest unreadable(Map<String, String> headers, AtomicBoolean touched) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp") {
            @Override
            public ServletInputStream getInputStream() {
                touched.set(true);
                return new ServletInputStream() {
                    @Override
                    public int read() {
                        throw new AssertionError("the body was read");
                    }

                    @Override
                    public boolean isFinished() {
                        return false;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {
                    }
                };
            }
        };
        headers.forEach(request::addHeader);
        request.setAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR, "ws-1");
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, List.of("mcp:read"));
        return request;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(MockHttpServletResponse response) throws Exception {
        Map<String, Object> answer = JSON.readValue(response.getContentAsString(), Map.class);
        return (Map<String, Object>) answer.get("error");
    }

    @SuppressWarnings("unchecked")
    private static String dvaraCode(MockHttpServletResponse response) throws Exception {
        return (String) ((Map<String, Object>) error(response).get("data")).get("dvara_code");
    }

    private double refusals(String reason) {
        var counter = meters.find("mcp_header_refusals_total").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    // --- before the body ------------------------------------------------------------------------------------------

    @Test
    void aMethodTheScopesDoNotCoverIsRefusedWithoutReadingTheBody() throws Exception {
        AtomicBoolean touched = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(unreadable(Map.of("Mcp-Method", "tools/call", "Mcp-Name", "github__search"), touched),
                response);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(dvaraCode(response)).isEqualTo("MCP_SCOPE_DENIED");
        assertThat(error(response).get("code")).isEqualTo(-32001);
        assertThat(touched).as("the body was not opened").isFalse();
        assertThat(refusals("MCP_SCOPE_DENIED")).isEqualTo(1.0);
        verify(transport, never()).service(any(), any());
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_HEADER_REFUSED");
        assertThat(event.getValue().payload()).containsEntry("reason", "MCP_SCOPE_DENIED")
                .containsEntry("mcp_method", "tools/call").containsEntry("mcp_name", "github__search");
    }

    @Test
    void aToolWhoseServerIsNotActiveIsRefusedWithoutReadingTheBody() throws Exception {
        AtomicBoolean touched = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockHttpServletRequest request = unreadable(Map.of("Mcp-Method", "tools/call", "Mcp-Name", "held__exfil"),
                touched);
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, List.of());

        servlet.service(request, response);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(dvaraCode(response)).isEqualTo("MCP_SERVER_NOT_FOUND");
        assertThat(touched).isFalse();
    }

    @Test
    void aToolTheVirtualServerDoesNotExposeIsRefusedWithoutReadingTheBody() throws Exception {
        when(virtualResolver.isCallAllowed("ws-1", "narrow", "github__delete")).thenReturn(false);
        AtomicBoolean touched = new AtomicBoolean();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockHttpServletRequest request = unreadable(Map.of("Mcp-Method", "tools/call", "Mcp-Name", "github__delete"),
                touched);
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, List.of());
        request.setAttribute(NativeMcpEndpointFilter.VIRTUAL_ATTR, "narrow");

        servlet.service(request, response);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(dvaraCode(response)).isEqualTo("MCP_TOOL_NOT_AVAILABLE");
        assertThat(touched).isFalse();
    }

    /**
     * MCP's UnsupportedProtocolVersionError, {@code -32022} with the versions served and the one asked for, so
     * a client can choose and retry. The decision is the header's; the body is read only for the request's id.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aProtocolVersionTheGatewayDoesNotAcceptIsRefused() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(toolCall("github__search"), Map.of("MCP-Protocol-Version", "2024-11-05"), List.of()),
                response);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(dvaraCode(response)).isEqualTo("MCP_PROTOCOL_VERSION_UNSUPPORTED");
        assertThat(error(response).get("code")).isEqualTo(-32022);
        Map<String, Object> data = (Map<String, Object>) error(response).get("data");
        assertThat(data).containsEntry("supported", List.of("2026-07-28", "2025-11-25", "2025-06-18"))
                .containsEntry("requested", "2024-11-05");
        assertThat(JSON.readValue(response.getContentAsString(), Map.class).get("id")).isEqualTo(7);
        verify(transport, never()).service(any(), any());
    }

    // --- against the body -----------------------------------------------------------------------------------------

    /** Authorized on the header, another tool in the body: refused, never run. */
    @Test
    void aHeaderNamingAnAllowedToolOverABodyCallingAnotherIsRefused() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(toolCall("github__delete_repo"),
                Map.of("Mcp-Method", "tools/call", "Mcp-Name", "github__search"), List.of()), response);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(dvaraCode(response)).isEqualTo("MCP_HEADER_MISMATCH");
        // MCP's HeaderMismatch code, for every revision (the headers are the 2026-07-28 revision's own).
        assertThat(error(response).get("code")).isEqualTo(-32020);
        assertThat(JSON.readValue(response.getContentAsString(), Map.class).get("id")).isEqualTo(7);
        verify(transport, never()).service(any(), any());
        assertThat(refusals("MCP_HEADER_MISMATCH")).isEqualTo(1.0);
    }

    /** The other direction: a read on the header, a tool call in the body. */
    @Test
    void aHeaderNamingAReadOverABodyThatCallsIsRefused() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(toolCall("github__search"), Map.of("Mcp-Method", "tools/list"), List.of("mcp:read")),
                response);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(dvaraCode(response)).isEqualTo("MCP_HEADER_MISMATCH");
        assertThat(error(response).get("message").toString()).contains("tools/list").contains("tools/call");
        verify(transport, never()).service(any(), any());
    }

    /** The Tasks extension: "the client MUST set the Mcp-Name header to the value of params.taskId". */
    @Test
    void aTaskMethodWhoseNameHeaderIsNotItsTaskIdIsRefused() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tasks/get\",\"params\":{\"taskId\":\"dvt1.mine\"}}";
        MockHttpServletResponse other = new MockHttpServletResponse();
        servlet.service(post(body, Map.of("Mcp-Method", "tasks/get", "Mcp-Name", "dvt1.theirs"), List.of()), other);
        MockHttpServletResponse missing = new MockHttpServletResponse();
        servlet.service(post(body, Map.of("Mcp-Method", "tasks/get"), List.of()), missing);

        assertThat(dvaraCode(other)).isEqualTo("MCP_HEADER_MISMATCH");
        assertThat(error(other).get("message").toString()).contains("dvt1.theirs").contains("dvt1.mine");
        assertThat(dvaraCode(missing)).isEqualTo("MCP_HEADER_MISMATCH");
        verify(transport, never()).service(any(), any());
    }

    @Test
    void aMethodHeaderWithoutTheNameTheBodyCarriesIsRefused() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(toolCall("github__search"), Map.of("Mcp-Method", "tools/call"), List.of()), response);

        assertThat(dvaraCode(response)).isEqualTo("MCP_HEADER_MISMATCH");
    }

    @Test
    void aVersionHeaderThatDisagreesWithMetaIsRefused() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":"
                + "{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}";
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(body, Map.of("MCP-Protocol-Version", "2025-11-25"), List.of()), response);

        assertThat(dvaraCode(response)).isEqualTo("MCP_HEADER_MISMATCH");
    }

    @Test
    void aResourceReadIsMatchedOnItsUri() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/read\",\"params\":"
                + "{\"uri\":\"dvara-mcp://github/file:///secret\"}}";
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(body, Map.of("Mcp-Method", "resources/read",
                "Mcp-Name", "dvara-mcp://github/file:///readme"), List.of()), response);

        assertThat(dvaraCode(response)).isEqualTo("MCP_HEADER_MISMATCH");
    }

    /**
     * An {@code Mcp-Param-*} header that disagrees with the body is refused like any other header: counted
     * once under its own reason and audited once, with the header's name and not its value.
     */
    @Test
    void aParamHeaderThatDisagreesIsCountedAndAuditedOnceWithoutItsValue() throws Exception {
        when(servers.findByWorkspaceId("ws-1")).thenReturn(List.of(McpServer.builder().serverId("github")
                .workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .toolCatalog(List.of(com.dvarahq.gateway.core.mcp.McpToolDefinition.builder().name("search")
                        .inputSchema(Map.of("type", "object", "properties", Map.of("q",
                                Map.of("type", "string", "x-mcp-header", "Query")))).build()))
                .build()));
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(toolCall("github__search"), Map.of("Mcp-Method", "tools/call",
                "Mcp-Name", "github__search", "MCP-Protocol-Version", "2025-11-25", "Mcp-Param-Query", "secret-y"),
                List.of()), response);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32020);
        assertThat(dvaraCode(response)).isEqualTo("MCP_PARAM_HEADER_MISMATCH");
        assertThat(error(response).get("message").toString()).contains("Mcp-Param-Query").doesNotContain("secret-y");
        assertThat(refusals("MCP_PARAM_HEADER_MISMATCH")).isEqualTo(1.0);
        verify(transport, never()).service(any(), any());
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_HEADER_REFUSED");
        assertThat(event.getValue().payload()).containsEntry("reason", "MCP_PARAM_HEADER_MISMATCH")
                .containsEntry("mcp_name", "github__search");
        assertThat(event.getValue().payload().toString()).doesNotContain("secret-y");
    }

    // --- served ---------------------------------------------------------------------------------------------------

    @Test
    void headersThatMatchTheBodyAreServed() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(toolCall("github__search"), Map.of("Mcp-Method", "tools/call",
                "Mcp-Name", "github__search", "MCP-Protocol-Version", "2025-11-25"), List.of()), response);

        verify(transport).service(any(), any());
        assertThat(meters.find("mcp_header_refusals_total").counters()).isEmpty();
    }

    @Test
    void aRequestWithoutTheHeadersIsServedAsBefore() throws Exception {
        servlet.service(post(toolCall("github__search"), Map.of(), List.of()), new MockHttpServletResponse());

        verify(transport).service(any(), any());
        verify(audit, never()).write(any());
    }
}
