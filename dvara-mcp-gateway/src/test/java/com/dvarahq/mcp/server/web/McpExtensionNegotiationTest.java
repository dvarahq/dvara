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
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MCP 2026-07-28 extensions are opt-in on both sides, so the gateway's answer is the grant. It grants only
 * what the workspace allows and it can serve, and records every refusal; the request itself always goes through.
 */
class McpExtensionNegotiationTest {

    private static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final String UI = "io.modelcontextprotocol/ui";
    private static final McpTransportContext CTX = McpTransportContext.create(Map.of(
            DvaraNativeMcpHandler.WORKSPACE_KEY, "workspace-1",
            DvaraNativeMcpHandler.TRACE_KEY, "trace-1"));

    private AuditWriter audit;
    private WorkspaceRepository workspaces;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("workspace-1")).thenReturn(Optional.of(workspace(Map.of())));
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        McpServerRepository repo = mock(McpServerRepository.class);
        when(repo.findByWorkspaceId("workspace-1")).thenReturn(List.of());
        handler = new DvaraNativeMcpHandler(repo, mock(McpGatewayService.class), guardrail,
                new JacksonMcpJsonMapperSupplier().get(), mock(VirtualMcpResolver.class));
        governor(McpExtensionAllowList.NONE, Set.of());
    }

    private void governor(McpExtensionAllowList fleet, Set<String> served) {
        handler.setExtensionGovernor(new McpExtensionGovernor(fleet, workspaces, audit, served,
                Clock.fixed(Instant.parse("2026-10-01T10:00:00Z"), ZoneOffset.UTC)));
    }

    private static Workspace workspace(Map<String, Object> metadata) {
        return Workspace.builder().id("workspace-1").name("w").status(WorkspaceStatus.ACTIVE)
                .metadata(metadata).build();
    }

    private JSONRPCResponse call(String method, Object params) {
        return handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 1, params)).block();
    }

    private static Map<String, Object> init(Map<String, Object> extensions) {
        return Map.of("protocolVersion", "2025-06-18",
                "capabilities", Map.of("extensions", extensions),
                "clientInfo", Map.of("name", "ext-client", "version", "1.0"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> grantedIn(JSONRPCResponse resp) {
        assertThat(resp.error()).isNull();
        Map<String, Object> result = new JacksonMcpJsonMapperSupplier().get().convertValue(resp.result(), Map.class);
        assertThat(result.get("protocolVersion")).isEqualTo("2025-06-18");
        Map<String, Object> caps = (Map<String, Object>) result.get("capabilities");
        assertThat(caps).containsKey("tools");
        return (Map<String, Object>) caps.get("extensions");
    }

    private List<AuditEvent> events() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void byDefaultNoExtensionIsGrantedAndEachIsRecordedAsNotAllowed() {
        Map<String, Object> granted = grantedIn(call("initialize", init(Map.of(
                TASKS, Map.of(), UI, Map.of("mimeTypes", List.of("text/html;profile=mcp-app"))))));

        assertThat(granted).isEmpty();
        List<AuditEvent> events = events();
        assertThat(events).hasSize(2).allSatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(McpExtensionGovernor.DENIED_EVENT);
            assertThat(e.workspaceId()).isEqualTo("workspace-1");
            assertThat(e.payload()).containsEntry("reason", "not_allowed")
                    .containsEntry("usage", "initialize")
                    .containsEntry("client_name", "ext-client")
                    .containsEntry("client_version", "1.0")
                    .containsEntry("requested_protocol_version", "2025-06-18")
                    .containsEntry("trace_id", "trace-1");
        });
        assertThat(events).extracting(e -> e.payload().get("extension_id")).containsExactlyInAnyOrder(TASKS, UI);
    }

    @Test
    void anAllowedExtensionTheGatewayServesIsGrantedWithTheClientsSettings() {
        governor(McpExtensionAllowList.parse(TASKS), Set.of(TASKS));

        Map<String, Object> granted = grantedIn(call("initialize", init(Map.of(TASKS, Map.of("version", "1")))));

        assertThat(granted).containsOnlyKeys(TASKS);
        verify(audit, never()).write(any());
    }

    @Test
    void anAllowedExtensionTheGatewayCannotServeIsNotGranted() {
        governor(McpExtensionAllowList.parse(TASKS), Set.of());

        assertThat(grantedIn(call("initialize", init(Map.of(TASKS, Map.of()))))).isEmpty();
        assertThat(events()).singleElement().satisfies(e ->
                assertThat(e.payload()).containsEntry("reason", "not_supported"));
    }

    @Test
    void theWorkspaceListReplacesTheFleetDefault() {
        governor(McpExtensionAllowList.parse("io.modelcontextprotocol/*"), Set.of(TASKS, UI));
        when(workspaces.findById("workspace-1")).thenReturn(Optional.of(workspace(Map.of(
                McpExtensionGovernor.WORKSPACE_KEY, "com.example/charts@2"))));

        Map<String, Object> granted = grantedIn(call("initialize", init(Map.of(TASKS, Map.of()))));

        assertThat(granted).isEmpty();
        assertThat(events()).singleElement().satisfies(e ->
                assertThat(e.payload()).containsEntry("reason", "not_allowed"));
    }

    @Test
    void aPinnedVersionRefusesAnotherVersion() {
        governor(McpExtensionAllowList.parse(TASKS + "@2"), Set.of(TASKS));

        assertThat(grantedIn(call("initialize", init(Map.of(TASKS, Map.of("version", "1")))))).isEmpty();
        assertThat(events()).singleElement().satisfies(e -> assertThat(e.payload())
                .containsEntry("reason", "version_not_allowed")
                .containsEntry("extension_version", "1"));
    }

    @Test
    void aMalformedIdentifierIsRefused() {
        governor(McpExtensionAllowList.parse("io.modelcontextprotocol/*"), Set.of(TASKS));

        assertThat(grantedIn(call("initialize", init(Map.of("tasks", Map.of()))))).isEmpty();
        assertThat(events()).singleElement().satisfies(e ->
                assertThat(e.payload()).containsEntry("reason", "invalid_identifier"));
    }

    @Test
    void aClientDeclaringNoExtensionsGetsTheSameAnswerAsBefore() {
        JSONRPCResponse resp = call("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of()));

        assertThat(resp.error()).isNull();
        assertThat(resp.result()).isInstanceOf(McpSchema.InitializeResult.class);
        verify(audit, never()).write(any());
    }

    /** A 2026-07-28 client declares its extensions in each request's _meta. */
    @Test
    void extensionsDeclaredInMetaAreRecordedAndTheRequestStillSucceeds() {
        JSONRPCResponse resp = call("tools/list", Map.of("_meta", Map.of(
                "io.modelcontextprotocol/protocolVersion", "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities", Map.of("extensions", Map.of(UI, Map.of())),
                "io.modelcontextprotocol/clientInfo", Map.of("name", "stateless", "version", "2"))));

        assertThat(resp.error()).isNull();
        assertThat(events()).singleElement().satisfies(e -> assertThat(e.payload())
                .containsEntry("extension_id", UI)
                .containsEntry("usage", "request_meta")
                .containsEntry("client_name", "stateless")
                .containsEntry("requested_protocol_version", "2026-07-28"));
    }

    @Test
    void anUnreadableWorkspaceAllowsNothing() {
        governor(McpExtensionAllowList.parse(TASKS), Set.of(TASKS));
        when(workspaces.findById("workspace-1")).thenThrow(new IllegalStateException("store down"));

        assertThat(grantedIn(call("initialize", init(Map.of(TASKS, Map.of()))))).isEmpty();
    }

    @Test
    void aFailingAuditWriterDoesNotBreakTheHandshake() {
        org.mockito.Mockito.doThrow(new IllegalStateException("spool full")).when(audit).write(any());

        assertThat(grantedIn(call("initialize", init(Map.of(TASKS, Map.of()))))).isEmpty();
    }
}
