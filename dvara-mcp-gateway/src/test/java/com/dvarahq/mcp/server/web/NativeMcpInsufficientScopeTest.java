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

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.auth.McpAccessTokenValidator;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.core.auth.McpOAuthProperties;
import com.dvarahq.mcp.core.auth.OAuthTestTokens;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * A tool call on native {@code /mcp} with an OAuth token that lacks {@code mcp:call} is answered with HTTP
 * {@code 403} and {@code WWW-Authenticate: Bearer error="insufficient_scope", scope="mcp:call"}, so a standard client
 * can step up its token. It was HTTP {@code 200} with the refusal only inside the JSON-RPC error, and no challenge.
 */
class NativeMcpInsufficientScopeTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private final HttpServletStatelessServerTransport transport = mock(HttpServletStatelessServerTransport.class);
    private final com.dvarahq.core.audit.AuditWriter audit = mock(com.dvarahq.core.audit.AuditWriter.class);
    private NativeMcpServlet servlet;

    @BeforeEach
    void setUp() {
        OAuthTestTokens tokens = new OAuthTestTokens();
        McpOAuthProperties properties = tokens.properties();
        McpCallerAuthenticator authenticator = new McpCallerAuthenticator(mock(ApiKeyRepository.class), properties,
                new McpAccessTokenValidator(properties, tokens.keys()));
        authenticator.setAuditWriter(audit);
        McpHeaderGate gate = new McpHeaderGate(mock(McpServerRepository.class), mock(VirtualMcpResolver.class),
                null, null);
        gate.setAuthenticator(authenticator);
        servlet = new NativeMcpServlet(transport, mock(DvaraNativeMcpHandler.class), JSON, 1024 * 1024);
        servlet.setHeaderGate(gate);
    }

    private static MockHttpServletRequest call(String method, List<String> scopes) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        String params = "tools/call".equals(method) ? ",\"params\":{\"name\":\"fs__read\",\"arguments\":{}}" : "";
        request.setContent(("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"" + method + "\"" + params + "}")
                .getBytes(StandardCharsets.UTF_8));
        McpCaller caller = new McpCaller(McpCaller.Method.OAUTH, "ws-1", "agent-sub", null, scopes,
                OAuthTestTokens.ISSUER_A, "agent-sub");
        request.setAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR, "ws-1");
        request.setAttribute(NativeMcpEndpointFilter.SCOPES_ATTR, scopes);
        request.setAttribute(NativeMcpEndpointFilter.CALLER_ATTR, caller);
        return request;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(MockHttpServletResponse response) throws Exception {
        return (Map<String, Object>) JSON.readValue(response.getContentAsString(), Map.class).get("error");
    }

    @Test
    void aReadOnlyTokenCallingAToolGets403AndAnInsufficientScopeChallenge() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(call("tools/call", List.of("mcp:read")), response);

        assertThat(response.getStatus()).isEqualTo(403);
        String challenge = response.getHeader("WWW-Authenticate");
        assertThat(challenge).startsWith("Bearer ")
                .contains("error=\"insufficient_scope\"")
                .contains("scope=\"mcp:call\"")
                .contains("resource_metadata=\"");
        Map<String, Object> error = error(response);
        assertThat(error.get("code")).isEqualTo(-32001);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) error.get("data");
        assertThat(data).containsEntry("dvara_code", "MCP_SCOPE_DENIED").containsEntry("http_status", 403)
                .containsEntry("required_scope", "mcp:call");
        verify(transport, never()).service(any(), any());
    }

    /** The refusal is recorded once, with the caller by identifiers, the tool and the scope needed. */
    @Test
    void theRefusalIsRecordedAsAnAuthRefusal() throws Exception {
        MockHttpServletRequest request = call("tools/call", List.of("mcp:read"));
        request.setAttribute(McpTraceIdFilter.ATTR, "trace-3");

        servlet.service(request, new MockHttpServletResponse());

        org.mockito.ArgumentCaptor<com.dvarahq.core.audit.AuditEvent> events =
                org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        verify(audit, org.mockito.Mockito.times(1)).write(events.capture());
        assertThat(events.getValue().eventType()).isEqualTo("MCP_AUTH_REFUSED");
        assertThat(events.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(events.getValue().payload())
                .containsEntry("reason", "MCP_SCOPE_DENIED")
                .containsEntry("operation", "tools/call")
                .containsEntry("tool_name", "fs__read")
                .containsEntry("required_scope", "mcp:call")
                .containsEntry("auth_method", "oauth")
                .containsEntry("user_id", "agent-sub")
                .containsEntry("surface", "native")
                .containsEntry("trace_id", "trace-3");
    }

    @Test
    void aReadOnlyTokenMayStillListTools() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(call("tools/list", List.of("mcp:read")), response);

        verify(transport).service(any(), any());
        assertThat(response.getHeader("WWW-Authenticate")).isNull();
    }

    @Test
    void aTokenWithBothScopesCallsTheTool() throws Exception {
        servlet.service(call("tools/call", List.of("mcp:read", "mcp:call")), new MockHttpServletResponse());

        verify(transport).service(any(), any());
    }

    @Test
    void aTokenWithNoScopesIsHeldToThemAsTheChainHoldsIt() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(call("tools/list", List.of()), response);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getHeader("WWW-Authenticate")).contains("scope=\"mcp:read\"");
    }
}
