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
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import com.dvarahq.mcp.core.filter.McpTaskFilter;
import com.dvarahq.mcp.core.tasks.McpTaskHandles;
import com.dvarahq.mcp.core.tasks.McpTasks;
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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} on {@code /mcp}. Served on 2026-07-28 only,
 * to a caller granted the Tasks extension on the request; the task id is the gateway's handle, opened for the caller's
 * workspace and turned into the server's own id on the governed request. {@code tasks/list} does not exist.
 */
class McpTaskMethodsTest {

    private static final Map<String, Object> TASKS = Map.of(McpTasks.EXTENSION_ID, Map.of());
    private final McpTaskHandles handles = McpTaskHandles.fromAuditSecret("secret", Duration.ofDays(7),
            Clock.systemUTC());

    private AuditWriter audit;
    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        gateway = mock(McpGatewayService.class);
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("resultType", "complete", "taskId", "dvt1.from-filter", "status", "working")).build());
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        handler = new DvaraNativeMcpHandler(mock(McpServerRepository.class), gateway, guardrail,
                new JacksonMcpJsonMapperSupplier().get(), mock(VirtualMcpResolver.class));
        handler.setAuditWriter(audit);
        handler.setTaskHandles(handles);
        handler.setExtensionGovernor(governor("io.modelcontextprotocol/*"));
    }

    private McpExtensionGovernor governor(String allowed) {
        McpExtensionGovernor governor = new McpExtensionGovernor(McpExtensionAllowList.parse(allowed), null, audit,
                Set.of(), Clock.systemUTC());
        governor.setRelays(new McpExtensionRelays(List.of(McpTasks.RELAY)));
        return governor;
    }

    private static McpTransportContext context(String workspaceId, String version) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(DvaraNativeMcpHandler.WORKSPACE_KEY, workspaceId);
        values.put(DvaraNativeMcpHandler.TRACE_KEY, "trace-1");
        if (version != null) {
            values.put(DvaraNativeMcpHandler.PROTOCOL_KEY, version);
        }
        return McpTransportContext.create(values);
    }

    private JSONRPCResponse send(String workspaceId, String version, String method, Map<String, Object> params,
                                 Map<String, Object> extensions) {
        Map<String, Object> withMeta = new LinkedHashMap<>(params);
        Map<String, Object> capabilities = extensions == null ? Map.of() : Map.of("extensions", extensions);
        withMeta.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", "2026-07-28",
                "io.modelcontextprotocol/clientInfo", Map.of("name", "c", "version", "1"),
                "io.modelcontextprotocol/clientCapabilities", capabilities));
        return handler.handleRequest(context(workspaceId, version),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 1, withMeta)).block();
    }

    private JSONRPCResponse send(String method, Map<String, Object> params, Map<String, Object> extensions) {
        return send("ws-1", "2026-07-28", method, params, extensions);
    }

    private List<AuditEvent> events() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void aPollGoesToTheServerTheHandleNamesWithItsOwnTaskId() {
        String handle = handles.seal("ws-1", "srv", "up-7", "key:k1");

        JSONRPCResponse response = send(McpTasks.GET, Map.of("taskId", handle), TASKS);

        assertThat(response.error()).isNull();
        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        McpRequest request = governed.getValue();
        assertThat(request.getOperation()).isEqualTo(McpTasks.GET);
        assertThat(request.getServerId()).isEqualTo("srv");
        assertThat(request.getBody()).isEqualTo(Map.of("taskId", "up-7"));
        assertThat(request.getTaskHandle()).isEqualTo(handle);
        assertThat(request.getTaskOwner()).isEqualTo("key:k1");
        assertThat(request.getTaskRef()).isEqualTo(McpTaskHandles.ref("srv", "up-7"));
        assertThat(request.getGrantedExtensions()).containsOnlyKeys(McpTasks.EXTENSION_ID);
        assertThat(request.isInputRequestsRelayable()).isTrue();
    }

    @Test
    void anUpdateCarriesItsAnswers() {
        String handle = handles.seal("ws-1", "srv", "up-7", "key:k1");

        send(McpTasks.UPDATE, Map.of("taskId", handle, "inputResponses", Map.of("confirm", "yes")), TASKS);

        ArgumentCaptor<McpRequest> governed = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(governed.capture());
        assertThat(governed.getValue().getBody()).isEqualTo(Map.of("taskId", "up-7",
                "inputResponses", Map.of("confirm", "yes")));
    }

    /** The extension: servers "MUST return" -32021 "for non-declaring clients issuing tasks/get, tasks/update, ...". */
    @Test
    void aCallerThatDidNotDeclareTasksIsToldTheCapabilityIsMissing() {
        String handle = handles.seal("ws-1", "srv", "up-7", "key:k1");

        JSONRPCResponse response = send(McpTasks.GET, Map.of("taskId", handle), null);

        assertThat(response.error().code()).isEqualTo(-32021);
        assertThat(response.error().data()).isEqualTo(McpTasks.REQUIRED_CAPABILITIES);
        verify(gateway, never()).execute(any());
        assertThat(events()).anySatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(McpTaskFilter.REFUSED_EVENT);
            assertThat(e.payload()).containsEntry("reason", "not_declared").containsEntry("operation", McpTasks.GET);
        });
    }

    /** Declared, but this workspace does not allow it: the gateway does not offer the methods. */
    @Test
    void aCallerWhoseWorkspaceDoesNotAllowTasksIsToldTheMethodIsNotFound() {
        handler.setExtensionGovernor(governor("com.example/*"));
        String handle = handles.seal("ws-1", "srv", "up-7", "key:k1");

        JSONRPCResponse response = send(McpTasks.CANCEL, Map.of("taskId", handle), TASKS);

        assertThat(response.error().code()).isEqualTo(-32601);
        verify(gateway, never()).execute(any());
        assertThat(events()).anySatisfy(e -> assertThat(e.payload()).containsEntry("reason", "not_granted"));
    }

    /** Another workspace's task, a forged handle and the server's own id are all "not found", and none is sent. */
    @Test
    void aTaskOfAnotherWorkspaceOrAForgedIdIsNotFound() {
        String otherWorkspaces = handles.seal("ws-2", "srv", "up-7", "key:k9");
        String otherGateways = McpTaskHandles.fromAuditSecret("other", Duration.ofDays(7), Clock.systemUTC())
                .seal("ws-1", "srv", "up-7", "key:k1");

        for (String taskId : List.of(otherWorkspaces, otherGateways, "up-7")) {
            JSONRPCResponse response = send(McpTasks.GET, Map.of("taskId", taskId), TASKS);
            assertThat(response.error().code()).as(taskId).isEqualTo(-32602);
            assertThat(response.error().message()).isEqualTo("Failed to retrieve task: Task not found");
        }
        verify(gateway, never()).execute(any());
        assertThat(events()).filteredOn(e -> McpTaskFilter.REFUSED_EVENT.equals(e.eventType()))
                .extracting(e -> e.payload().get("reason"))
                .containsExactly("other_workspace", "unknown_task", "unknown_task");
    }

    /** McpTaskFilter's refusal of another key's task reaches the caller as the extension's "not found". */
    @Test
    void anotherKeysTaskIsAnsweredAsNotFound() {
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(404)
                .errorCode(McpTaskFilter.NOT_FOUND).errorMessage("Failed to retrieve task: Task not found").build());

        JSONRPCResponse response = send(McpTasks.GET, Map.of("taskId", handles.seal("ws-1", "srv", "up-7",
                "key:k1")), TASKS);

        assertThat(response.error().code()).isEqualTo(-32602);
        assertThat(response.error().message()).isEqualTo("Failed to retrieve task: Task not found");
    }

    @Test
    void aTaskMethodOnAHandshakeRevisionIsNotFound() {
        JSONRPCResponse response = send("ws-1", null, McpTasks.GET, Map.of("taskId", "x"), TASKS);

        assertThat(response.error().code()).isEqualTo(-32601);
        assertThat(response.error().message()).contains("2026-07-28 only");
        verify(gateway, never()).execute(any());
    }

    /** The extension: "Because there is no tasks/list, a server cannot inadvertently leak" one caller's tasks. */
    @Test
    void thereIsNoTasksList() {
        JSONRPCResponse response = send("tasks/list", Map.of(), TASKS);

        assertThat(response.error().code()).isEqualTo(-32601);
        verify(gateway, never()).execute(any());
    }

    @Test
    void aTaskMethodWithoutATaskIdIsInvalid() {
        assertThat(send(McpTasks.GET, Map.of(), TASKS).error().code()).isEqualTo(-32602);
    }

    /** A task the server created on a tools/call goes back whole: its taskId, status and ttlMs. */
    @Test
    @SuppressWarnings("unchecked")
    void aCreatedTaskGoesBackWhole() {
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200).body(Map.of(
                "resultType", "task", "taskId", "dvt1.h", "status", "working", "ttlMs", 60_000)).build());

        JSONRPCResponse response = send("tools/call", Map.of("name", "srv__slow", "arguments", Map.of()), TASKS);

        assertThat((Map<String, Object>) response.result()).containsEntry("resultType", "task")
                .containsEntry("taskId", "dvt1.h").containsEntry("ttlMs", 60_000);
    }
}
