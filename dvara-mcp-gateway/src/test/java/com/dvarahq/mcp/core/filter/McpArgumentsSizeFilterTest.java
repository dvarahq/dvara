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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The MCP plane's limit on a tool call's arguments. */
class McpArgumentsSizeFilterTest {

    private final AuditWriter audit = mock(AuditWriter.class);
    private final McpToolCallRepository toolCalls = mock(McpToolCallRepository.class);
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
    private final AtomicInteger forwarded = new AtomicInteger();
    private final McpFilterChain chain = req -> {
        forwarded.incrementAndGet();
        return McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    };

    private McpArgumentsSizeFilter filter(long fleet) {
        return new McpArgumentsSizeFilter(fleet, workspaces, audit, toolCalls);
    }

    private static McpRequest call(Map<String, Object> arguments) {
        return McpRequest.builder().workspaceId("ws-1").serverId("notes").operation("tools/call").toolName("save")
                .traceId("trace-1").sessionId("s-1").body(Map.of("name", "save", "arguments", arguments)).build();
    }

    @Test
    void argumentsOverTheLimitAreRefused413BeforeTheRestOfTheChainAndRecordedAsADeny() {
        McpRequest request = call(Map.of("text", "x".repeat(200)));

        McpResponse response = filter(100).filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(413);
        assertThat(response.getErrorCode()).isEqualTo("MCP_ARGUMENTS_TOO_LARGE");
        assertThat(response.getBody().toString()).contains("mcp_arguments_too_large").contains("limit of 100 bytes");
        assertThat(forwarded).as("nothing after the filter ran").hasValue(0);
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_ARGUMENTS_TOO_LARGE");
        assertThat(event.getValue().payload())
                .containsEntry("policy_decision", "DENY")
                .containsEntry("error_code", "MCP_ARGUMENTS_TOO_LARGE")
                .containsEntry("max_arguments_bytes", 100L)
                .containsEntry("tool_name", "save")
                .containsEntry("trace_id", "trace-1");
        assertThat(event.getValue().payload().toString()).as("the arguments are never recorded").doesNotContain("xxx");

        ArgumentCaptor<McpToolCallRecord> row = ArgumentCaptor.forClass(McpToolCallRecord.class);
        verify(toolCalls).save(row.capture());
        assertThat(row.getValue().getPolicyDecision()).isEqualTo("DENY");
        assertThat(row.getValue().getErrorCode()).isEqualTo("MCP_ARGUMENTS_TOO_LARGE");
        assertThat(row.getValue().getHttpStatus()).isEqualTo(413);
    }

    @Test
    void argumentsAtTheLimitPass() {
        Map<String, Object> arguments = Map.of("text", "abc");
        long size = McpArgumentsSizeFilter.jsonBytes(arguments);

        McpResponse response = filter(size).filter(call(arguments), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(forwarded).hasValue(1);
        verify(audit, never()).write(any());
    }

    @Test
    void theSizeIsTheArgumentsJsonInUtf8Bytes() {
        // {"t":"é"} is 9 characters and 10 bytes.
        assertThat(McpArgumentsSizeFilter.jsonBytes(Map.of("t", "é"))).isEqualTo(10);
    }

    @Test
    void onlyToolCallsAreChecked() {
        McpRequest list = McpRequest.builder().workspaceId("ws-1").serverId("notes").operation("tools/list")
                .body(Map.of("arguments", Map.of("text", "x".repeat(200)))).build();

        assertThat(filter(10).filter(list, chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aFleetLimitOfZeroTurnsTheLimitOff() {
        assertThat(filter(0).filter(call(Map.of("text", "x".repeat(5000))), chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aWorkspaceValueReplacesTheFleetLimit() {
        workspace(Map.of("mcp.limits.max-arguments-bytes", "10000"));

        assertThat(filter(100).filter(call(Map.of("text", "x".repeat(500))), chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aWorkspaceValueThatIsNotAPositiveWholeNumberIsIgnored() {
        for (Object bad : List.of("0", "-1", "lots", 1.5, "")) {
            workspace(Map.of("mcp.limits.max-arguments-bytes", bad));

            assertThat(filter(100).filter(call(Map.of("text", "x".repeat(500))), chain).getHttpStatus())
                    .as(String.valueOf(bad)).isEqualTo(413);
        }
    }

    @Test
    void aWorkspaceThatCannotBeReadGetsTheFleetLimit() {
        when(workspaces.findById("ws-1")).thenThrow(new IllegalStateException("store down"));

        assertThat(filter(100).filter(call(Map.of("text", "x".repeat(500))), chain).getHttpStatus()).isEqualTo(413);
    }

    @Test
    void aRestBridgeCallsFlatArgumentsAreCounted() {
        McpRequest request = McpRequest.builder().workspaceId("ws-1").serverId("bridge").operation("tools/call")
                .toolName("fetch").body(Map.of("name", "fetch", "q", "x".repeat(500)))
                .resolvedServer(McpServer.builder().serverId("bridge").transport(McpTransport.REST_BRIDGE).build())
                .build();

        assertThat(filter(100).filter(request, chain).getHttpStatus()).isEqualTo(413);
    }

    @Test
    void itRunsBeforeTheSchemaCheckPolicyAndThePiiScan() {
        assertThat(filter(1).order()).isGreaterThan(400).isLessThan(480);
    }

    @Test
    void problemsNameTheKeyForAValueThatIsNotAPositiveWholeNumber() {
        assertThat(McpArgumentsSizeFilter.problems(Map.of("mcp.limits.max-arguments-bytes", "1MB")))
                .singleElement().asString().contains("mcp.limits.max-arguments-bytes").contains("'1MB'");
        assertThat(McpArgumentsSizeFilter.problems(Map.of("mcp.limits.max-arguments-bytes", 1048576))).isEmpty();
        assertThat(McpArgumentsSizeFilter.problems(Map.of("mcp.limits.max-arguments-bytes", " "))).isEmpty();
        assertThat(McpArgumentsSizeFilter.problems(null)).isEmpty();
    }

    private void workspace(Map<String, Object> metadata) {
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder().id("ws-1").name("ws")
                .status(WorkspaceStatus.ACTIVE).metadata(new HashMap<>(metadata))
                .createdAt(Instant.now()).updatedAt(Instant.now()).build()));
    }
}
