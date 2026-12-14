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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import org.junit.jupiter.api.Test;

import com.dvarahq.core.audit.AuditEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A suspended workspace must not reach a peer agent. Companion to the MCP test. */
class A2aWorkspaceSuspensionTest {

    private final ApiKeyRepository keys = mock(ApiKeyRepository.class);
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
    private final A2aAuthFilter filter = new A2aAuthFilter(keys, workspaces);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private A2aRequest request() {
        when(keys.findByKeyHash(anyString())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("agent").status(ApiKeyStatus.ACTIVE).build()));
        A2aRequest request = new A2aRequest();
        request.setPrincipal("dv_live_secret");
        return request;
    }

    private void workspaceIs(WorkspaceStatus status) {
        when(workspaces.findById(anyString()))
                .thenReturn(Optional.of(Workspace.builder().id("t1").name("t").status(status).build()));
    }

    @Test
    void suspendedWorkspace_isRefused() {
        A2aRequest request = request();
        workspaceIs(WorkspaceStatus.SUSPENDED);

        A2aResponse response = filter.filter(request, terminal);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_WORKSPACE_SUSPENDED");
    }

    @Test
    void activeWorkspace_passesThrough() {
        A2aRequest request = request();
        workspaceIs(WorkspaceStatus.ACTIVE);

        assertThat(filter.filter(request, terminal).getHttpStatus()).isEqualTo(200);
    }

    /** The hop must not be dispatched — see the MCP companion for why status alone is not enough. */
    @Test
    void suspendedWorkspace_neverReachesTheChain() {
        A2aRequest request = request();
        workspaceIs(WorkspaceStatus.SUSPENDED);
        boolean[] reached = {false};

        filter.filter(request, req -> {
            reached[0] = true;
            return A2aResponse.builder().httpStatus(200).build();
        });

        assertThat(reached[0]).isFalse();
    }

    /** Fails open on a lookup failure, deliberately — see the filter's class note. */
    @Test
    void repositoryFailure_allowsRatherThanBlockingEveryWorkspace() {
        A2aRequest request = request();
        when(workspaces.findById(anyString())).thenThrow(new IllegalStateException("pg down"));

        assertThat(filter.filter(request, terminal).getHttpStatus()).isEqualTo(200);
    }

    /** Each refused hop is recorded as the LLM plane records a refused call, naming the plane and agent. */
    @Test
    void suspendedWorkspace_writesABlockEvent() {
        A2aRequest request = request();
        request.setTargetAgentId("peer-1");
        request.setOperation("message/send");
        request.setTraceId("trace-2119");
        when(workspaces.findById(anyString())).thenReturn(Optional.of(Workspace.builder().id("t1").name("t")
                .status(WorkspaceStatus.SUSPENDED).build()));
        List<AuditEvent> written = new ArrayList<>();
        filter.setAuditWriter(written::add);

        filter.filter(request, terminal);

        assertThat(written).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("WORKSPACE_SUSPENDED_BLOCK");
            assertThat(e.workspaceId()).isEqualTo("t1");
            assertThat(e.payload()).containsEntry("reason", "manual")
                    .containsEntry("plane", "a2a")
                    .containsEntry("target_agent_id", "peer-1")
                    .containsEntry("operation", "message/send")
                    .containsEntry("trace_id", "trace-2119");
        });
    }

    @Test
    void activeWorkspace_writesNoBlockEvent() {
        A2aRequest request = request();
        workspaceIs(WorkspaceStatus.ACTIVE);
        List<AuditEvent> written = new ArrayList<>();
        filter.setAuditWriter(written::add);

        filter.filter(request, terminal);

        assertThat(written).isEmpty();
    }
}
