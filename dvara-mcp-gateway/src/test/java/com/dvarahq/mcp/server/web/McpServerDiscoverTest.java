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
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code server/discover} answers "what can this server do". Through the gateway the answer is the gateway's,
 * for the calling workspace: never an upstream's answer passed through, and never a capability the workspace
 * cannot use. A discovery is a read of the catalog, so it is audited.
 */
class McpServerDiscoverTest {

    private AuditWriter audit;
    private McpServerRepository repo;
    private VirtualMcpResolver virtualResolver;
    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        repo = mock(McpServerRepository.class);
        virtualResolver = mock(VirtualMcpResolver.class);
        gateway = mock(McpGatewayService.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        when(repo.findByWorkspaceId("ws-a")).thenReturn(List.of(server("ws-a", "stub-a", McpServerStatus.ACTIVE)));
        when(repo.findByWorkspaceId("ws-empty")).thenReturn(List.of());
        handler = new DvaraNativeMcpHandler(repo, gateway, guardrail, new JacksonMcpJsonMapperSupplier().get(),
                virtualResolver, "9.9.9");
        handler.setAuditWriter(audit);
    }

    private static McpServer server(String workspace, String serverId, McpServerStatus status) {
        return McpServer.builder().id(serverId + "-row").serverId(serverId).workspaceId(workspace).status(status)
                .toolCatalog(List.of(
                        McpToolDefinition.builder().name("get_user").description("Reads a user").build(),
                        McpToolDefinition.builder().name("delete_report").description("Deletes a report").build()))
                .build();
    }

    private JSONRPCResponse discover(String workspace, Map<String, Object> extraContext) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, workspace);
        ctx.put(DvaraNativeMcpHandler.TRACE_KEY, "trace-1");
        ctx.putAll(extraContext);
        Map<String, Object> params = Map.of("_meta", Map.of(
                "io.modelcontextprotocol/protocolVersion", "2026-07-28",
                "io.modelcontextprotocol/clientInfo", Map.of("name", "disc-client", "version", "2.0"),
                "io.modelcontextprotocol/clientCapabilities", Map.of()));
        return handler.handleRequest(McpTransportContext.create(ctx),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, "server/discover", 1, params)).block();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(JSONRPCResponse response) {
        assertThat(response.error()).as("server/discover must be served, not refused").isNull();
        return new JacksonMcpJsonMapperSupplier().get().convertValue(response.result(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> caps(Map<String, Object> result) {
        assertThat(result.get("capabilities")).isInstanceOf(Map.class);
        return (Map<String, Object>) result.get("capabilities");
    }

    @Test
    void discoverIsServedByTheGatewayForTheCallingWorkspace() {
        Map<String, Object> result = result(discover("ws-a", Map.of()));

        assertThat(result).containsEntry("resultType", "complete");
        // Every revision the gateway serves, the stateless one first.
        assertThat(result.get("supportedVersions")).isEqualTo(List.of("2026-07-28", "2025-11-25", "2025-06-18"));
        assertThat(caps(result)).containsKey("tools");
        // What initialize offers, so a 2026-07-28 client that never sends initialize learns the same.
        assertThat(caps(result)).containsEntry("resources", Map.of("subscribe", false, "listChanged", false))
                .containsEntry("prompts", Map.of("listChanged", false)).containsKey("completions");
        assertThat(((Map<?, ?>) result.get("_meta")).get("io.modelcontextprotocol/serverInfo"))
                .isEqualTo(Map.of("name", "dvara-mcp-gateway", "version", "9.9.9"));
        // The gateway's answer, not a server's: no upstream is asked, and no tool is named.
        verifyNoInteractions(gateway);
        assertThat(result.toString()).doesNotContain("delete_report").doesNotContain("get_user");
    }

    /** A workspace with nothing it can call is not told the gateway offers tools. */
    @Test
    void aWorkspaceWithNoToolsIsNotOfferedTheToolsCapability() {
        Map<String, Object> result = result(discover("ws-empty", Map.of()));

        assertThat(caps(result)).doesNotContainKey("tools").doesNotContainKey("prompts")
                .doesNotContainKey("resources");
    }

    /** A server that is not ACTIVE is not advertised by tools/list, so it does not make tools discoverable either. */
    @Test
    void aSuspendedServerDoesNotMakeToolsDiscoverable() {
        when(repo.findByWorkspaceId("ws-s")).thenReturn(List.of(server("ws-s", "stub-s", McpServerStatus.SUSPENDED)));

        assertThat(caps(result(discover("ws-s", Map.of())))).doesNotContainKey("tools");
    }

    /** On a virtual server the answer is the virtual server's: a composition with no allowed tool offers none. */
    @Test
    void aVirtualServerWithNoAllowedToolOffersNoTools() {
        when(virtualResolver.curatedTools("ws-a", "narrow")).thenReturn(List.of());

        Map<String, Object> result = result(discover("ws-a", Map.of(DvaraNativeMcpHandler.VIRTUAL_KEY, "narrow")));

        assertThat(caps(result)).doesNotContainKey("tools").doesNotContainKey("prompts");
    }

    /** A key with scopes needs mcp:read to discover, as it does to list tools. */
    @Test
    void aKeyWithoutMcpReadCannotDiscover() {
        JSONRPCResponse response = discover("ws-a", Map.of(DvaraNativeMcpHandler.SCOPES_KEY, List.of("mcp:call")));

        assertThat(response.error()).isNotNull();
        assertThat(response.error().code()).isEqualTo(-32001);
    }

    /** A discovery is a read of the catalog: it is audited with what it answered. */
    @Test
    void aDiscoveryIsAudited() {
        result(discover("ws-a", Map.of()));

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(captor.capture());
        AuditEvent event = captor.getValue();
        assertThat(event.eventType()).isEqualTo("MCP_SERVER_DISCOVERED");
        assertThat(event.workspaceId()).isEqualTo("ws-a");
        assertThat(event.payload())
                .containsEntry("tools_available", 2)
                .containsEntry("capabilities", List.of("tools", "resources", "prompts", "completions"))
                .containsEntry("client_name", "disc-client")
                .containsEntry("client_version", "2.0")
                .containsEntry("requested_protocol_version", "2026-07-28")
                .containsEntry("trace_id", "trace-1");
    }
}
