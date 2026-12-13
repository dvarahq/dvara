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

import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import org.junit.jupiter.api.Test;

import com.dvarahq.core.audit.AuditEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A suspended workspace must not reach an MCP server.
 *
 * <p>The gap these cover shipped because every existing test of this surface asserted the API
 * <em>key's</em> status. A revoked key was refused, so the surface looked guarded, while a suspended
 * workspace holding a live key was not checked at all — and MCP is the plane that reaches outward.
 */
class McpWorkspaceSuspensionTest {

    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
    private final McpWorkspaceContextFilter filter = new McpWorkspaceContextFilter(workspaces);
    private final McpFilterChain terminal = req -> McpResponse.builder().httpStatus(200).build();

    private static McpRequest request() {
        return McpRequest.builder().serverId("s1").workspaceId("t1").build();
    }

    private void workspaceIs(WorkspaceStatus status) {
        when(workspaces.findById(anyString()))
                .thenReturn(Optional.of(Workspace.builder().id("t1").name("t").status(status).build()));
    }

    @Test
    void suspendedWorkspace_isRefused() {
        workspaceIs(WorkspaceStatus.SUSPENDED);

        McpResponse response = filter.filter(request(), terminal);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_workspace_suspended");
    }

    @Test
    void activeWorkspace_passesThrough() {
        workspaceIs(WorkspaceStatus.ACTIVE);

        assertThat(filter.filter(request(), terminal).getHttpStatus()).isEqualTo(200);
    }

    /**
     * The chain must not run at all — a 403 assembled after the tool call already went out would
     * satisfy the status assertion above while leaving the outward call made.
     */
    @Test
    void suspendedWorkspace_neverReachesTheChain() {
        workspaceIs(WorkspaceStatus.SUSPENDED);
        boolean[] reached = {false};

        filter.filter(request(), req -> {
            reached[0] = true;
            return McpResponse.builder().httpStatus(200).build();
        });

        assertThat(reached[0]).isFalse();
    }

    /** An unknown workspace is not a suspended one; it must not be refused on that basis. */
    @Test
    void unknownWorkspace_passesThrough() {
        when(workspaces.findById(anyString())).thenReturn(Optional.empty());

        assertThat(filter.filter(request(), terminal).getHttpStatus()).isEqualTo(200);
    }

    /**
     * Fails open, deliberately (see the filter's class note): suspension is rare and a database blip
     * is not, so a lookup failure must not become an MCP outage for every workspace.
     */
    @Test
    void repositoryFailure_allowsRatherThanBlockingEveryWorkspace() {
        when(workspaces.findById(anyString())).thenThrow(new IllegalStateException("pg down"));

        assertThat(filter.filter(request(), terminal).getHttpStatus()).isEqualTo(200);
    }

    /**
     * The refusal is in the MCP envelope every other MCP refusal uses, so a client branching on
     * {@code error.type} recognises it and an operator can correlate it by trace id.
     */
    @Test
    @SuppressWarnings("unchecked")
    void suspendedWorkspace_isRefusedInTheMcpEnvelope() {
        workspaceIs(WorkspaceStatus.SUSPENDED);
        McpRequest request = request();
        request.setTraceId("trace-2119");

        McpResponse response = filter.filter(request, terminal);

        Map<String, Object> error = (Map<String, Object>) ((Map<String, Object>) response.getBody()).get("error");
        assertThat(error).containsEntry("type", "mcp_error")
                .containsEntry("code", "mcp_workspace_suspended")
                .containsEntry("trace_id", "trace-2119");
    }

    /** Each refused request is recorded as the LLM plane records it, naming the plane and the server. */
    @Test
    void suspendedWorkspace_writesABlockEvent() {
        when(workspaces.findById(anyString())).thenReturn(Optional.of(Workspace.builder().id("t1").name("t")
                .status(WorkspaceStatus.SUSPENDED).metadata(Map.of("suspendedReason", "under_review")).build()));
        List<AuditEvent> written = new ArrayList<>();
        filter.setAuditWriter(written::add);
        McpRequest request = request();
        request.setOperation("tools/call");
        request.setToolName("search");
        request.setTraceId("trace-2119");

        filter.filter(request, terminal);

        assertThat(written).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("WORKSPACE_SUSPENDED_BLOCK");
            assertThat(e.workspaceId()).isEqualTo("t1");
            assertThat(e.payload()).containsEntry("reason", "under_review")
                    .containsEntry("plane", "mcp")
                    .containsEntry("server_id", "s1")
                    .containsEntry("operation", "tools/call")
                    .containsEntry("tool_name", "search")
                    .containsEntry("trace_id", "trace-2119");
        });
    }

    @Test
    void activeWorkspace_writesNoBlockEvent() {
        workspaceIs(WorkspaceStatus.ACTIVE);
        List<AuditEvent> written = new ArrayList<>();
        filter.setAuditWriter(written::add);

        filter.filter(request(), terminal);

        assertThat(written).isEmpty();
    }

    /** The 403 is the contract; a failing audit write must not turn it into anything else. */
    @Test
    void auditFailure_stillRefuses() {
        workspaceIs(WorkspaceStatus.SUSPENDED);
        filter.setAuditWriter(e -> { throw new IllegalStateException("spool full"); });

        assertThat(filter.filter(request(), terminal).getHttpStatus()).isEqualTo(403);
    }
}
