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
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
import com.dvarahq.mcp.core.extension.McpExtensionRelay;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the gateway grants a caller of a relayed extension. {@code server/discover} grants it only when one of
 * the workspace's servers declared it at sync; a request's grant goes with the governed request, for the
 * connector to declare to the upstream that serves the call.
 */
class McpUpstreamExtensionGrantTest {

    private static final String CHARTS = "com.example/charts";
    private static final McpTransportContext CTX = McpTransportContext.create(Map.of(
            DvaraNativeMcpHandler.WORKSPACE_KEY, "workspace-1",
            DvaraNativeMcpHandler.TRACE_KEY, "trace-1"));

    private AuditWriter audit;
    private McpServerRepository repo;
    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        repo = mock(McpServerRepository.class);
        gateway = mock(McpGatewayService.class);
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "ok")))).build());
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        handler = new DvaraNativeMcpHandler(repo, gateway, guardrail, new JacksonMcpJsonMapperSupplier().get(),
                mock(VirtualMcpResolver.class));
        McpExtensionGovernor governor = new McpExtensionGovernor(McpExtensionAllowList.parse("com.example/*"), null,
                audit, Set.of(), Clock.systemUTC());
        governor.setRelays(new McpExtensionRelays(List.of(new McpExtensionRelay(CHARTS, Set.of(CHARTS), Set.of()))));
        handler.setExtensionGovernor(governor);
    }

    private void servers(McpServer... servers) {
        when(repo.findByWorkspaceId("workspace-1")).thenReturn(List.of(servers));
    }

    private static McpServer server(String id, McpServerStatus status, Map<String, Object> declared) {
        return McpServer.builder().id("row-" + id).serverId(id).workspaceId("workspace-1").status(status)
                .declaredExtensions(declared).build();
    }

    private static Map<String, Object> meta(Map<String, Object> extensions) {
        return Map.of("io.modelcontextprotocol/protocolVersion", "2026-07-28",
                "io.modelcontextprotocol/clientInfo", Map.of("name", "c", "version", "1"),
                "io.modelcontextprotocol/clientCapabilities", Map.of("extensions", extensions));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> discoverGrants() {
        JSONRPCResponse response = handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION,
                "server/discover", 1, Map.of("_meta", meta(Map.of(CHARTS, Map.of("version", "2")))))).block();
        assertThat(response.error()).isNull();
        Map<String, Object> capabilities = (Map<String, Object>) ((Map<String, Object>) response.result())
                .get("capabilities");
        return (Map<String, Object>) capabilities.getOrDefault("extensions", Map.of());
    }

    @Test
    void discoverGrantsARelayedExtensionAServerOfTheWorkspaceDeclares() {
        servers(server("a", McpServerStatus.ACTIVE, Map.of()), server("b", McpServerStatus.ACTIVE,
                Map.of(CHARTS, Map.of())));

        assertThat(discoverGrants()).isEqualTo(Map.of(CHARTS, Map.of("version", "2")));
    }

    @Test
    void discoverRefusesItWhenNoActiveServerDeclaresIt() {
        servers(server("a", McpServerStatus.ACTIVE, null),
                server("b", McpServerStatus.DISABLED, Map.of(CHARTS, Map.of())));

        assertThat(discoverGrants()).isEmpty();
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).anySatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(McpExtensionGovernor.DENIED_EVENT);
            assertThat(e.payload()).containsEntry("reason", McpExtensionGovernor.NOT_OFFERED)
                    .containsEntry("extension_id", CHARTS);
        });
    }

    @Test
    void aRequestsGrantGoesWithTheGovernedCall() {
        servers(server("stub", McpServerStatus.ACTIVE, Map.of(CHARTS, Map.of())));

        handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION, "tools/call", 1, Map.of(
                "name", "stub__echo", "arguments", Map.of(),
                "_meta", meta(Map.of(CHARTS, Map.of("version", "2"), "com.other/thing", Map.of()))))).block();

        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getGrantedExtensions()).isEqualTo(Map.of(CHARTS, Map.of("version", "2")));
    }

    @Test
    void aRequestThatDeclaresNoneCarriesNoGrant() {
        servers(server("stub", McpServerStatus.ACTIVE, Map.of(CHARTS, Map.of())));

        handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION, "tools/call", 1, Map.of(
                "name", "stub__echo", "arguments", Map.of()))).block();

        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getGrantedExtensions()).isNull();
    }
}
