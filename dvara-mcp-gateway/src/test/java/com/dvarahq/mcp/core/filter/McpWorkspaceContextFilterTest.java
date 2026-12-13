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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class McpWorkspaceContextFilterTest {

    private McpWorkspaceContextFilter filter;
    private McpFilterChain chain;
    private com.dvarahq.core.workspace.WorkspaceRepository workspaces;

    @BeforeEach
    void setUp() {
        workspaces = mock(com.dvarahq.core.workspace.WorkspaceRepository.class);
        when(workspaces.findById(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(java.util.Optional.empty());
        filter = new McpWorkspaceContextFilter(workspaces);
        chain = mock(McpFilterChain.class);
    }

    @Test
    void nullWorkspaceId_returns403() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId(null).build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_workspace_required");
        // The body's code is what the caller reads: lower case, in the MCP envelope.
        assertThat(response.getBody()).isEqualTo(java.util.Map.of("error", java.util.Map.of(
                "message", "Workspace context is required for MCP requests",
                "type", "mcp_error",
                "code", "mcp_workspace_required")));
        verify(chain, never()).doFilter(any());
    }

    @Test
    void blankWorkspaceId_returns403() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId("  ").build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_workspace_required");
        verify(chain, never()).doFilter(any());
    }

    @Test
    void emptyWorkspaceId_returns403() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId("").build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_workspace_required");
        verify(chain, never()).doFilter(any());
    }

    @Test
    void validWorkspaceId_passesThrough() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId("workspace-1").build();
        McpResponse expected = McpResponse.builder().httpStatus(200).body(Map.of()).build();
        when(chain.doFilter(request)).thenReturn(expected);

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(chain).doFilter(request);
    }

    @Test
    void mdcSetDuringChain() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId("workspace-abc").build();
        AtomicReference<String> capturedMdc = new AtomicReference<>();

        McpFilterChain capturingChain = req -> {
            capturedMdc.set(MDC.get("workspace_id"));
            return McpResponse.builder().httpStatus(200).body(Map.of()).build();
        };

        filter.filter(request, capturingChain);

        assertThat(capturedMdc.get()).isEqualTo("workspace-abc");
    }

    @Test
    void mdcCleanedAfterChain() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId("workspace-abc").build();
        when(chain.doFilter(request)).thenReturn(McpResponse.builder().httpStatus(200).body(Map.of()).build());

        filter.filter(request, chain);

        assertThat(MDC.get("workspace_id")).isNull();
    }

    @Test
    void mdcCleanedOnException() {
        McpRequest request = McpRequest.builder().serverId("s1").workspaceId("workspace-abc").build();
        when(chain.doFilter(request)).thenThrow(new RuntimeException("boom"));

        try {
            filter.filter(request, chain);
        } catch (RuntimeException ignored) {
        }

        assertThat(MDC.get("workspace_id")).isNull();
    }

    @Test
    void order_is300() {
        assertThat(filter.order()).isEqualTo(300);
    }
}
