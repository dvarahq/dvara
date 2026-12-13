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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Native {@code /mcp} refuses a suspended workspace before the filter chain runs, so the chain's
 * {@code WORKSPACE_SUSPENDED_BLOCK} was never written for it. The endpoint filter now writes the same event.
 */
class NativeMcpSuspendedWorkspaceAuditTest {

    private ApiKeyRepository apiKeys;
    private WorkspaceRepository workspaces;
    private AuditWriter auditWriter;
    private FilterChain chain;
    private NativeMcpEndpointFilter filter;
    private String rawKey;

    @BeforeEach
    void setUp() {
        apiKeys = mock(ApiKeyRepository.class);
        rawKey = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(rawKey))).thenReturn(Optional.of(ApiKey.builder()
                .id("key-1").workspaceId("ws-1").name("key").status(ApiKeyStatus.ACTIVE).build()));
        workspaces = mock(WorkspaceRepository.class);
        auditWriter = mock(AuditWriter.class);
        chain = mock(FilterChain.class);
        filter = new NativeMcpEndpointFilter(apiKeys, List.of(), workspaces);
        filter.setAuditWriter(auditWriter);
    }

    private void workspaceIs(WorkspaceStatus status, Map<String, Object> metadata) {
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder()
                .id("ws-1").name("w").status(status).metadata(metadata).build()));
    }

    private MockHttpServletResponse call(String body) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
        req.setServletPath("/mcp");
        req.addHeader("Accept", "application/json, text/event-stream");
        req.addHeader("Authorization", "Bearer " + rawKey);
        req.setContent(body.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        resp.setHeader(McpTraceIdFilter.HEADER, "trace-9");
        filter.doFilter(req, resp, chain);
        return resp;
    }

    @Test
    void aCallFromASuspendedWorkspaceWritesOneBlockEventWithPlaneMcp() throws Exception {
        workspaceIs(WorkspaceStatus.SUSPENDED, Map.of("suspendedReason", "under_review"));

        MockHttpServletResponse resp = call(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"fs__read\"}}");

        assertThat(resp.getStatus()).isEqualTo(403);
        verify(chain, never()).doFilter(any(), any());
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(1)).write(events.capture());
        AuditEvent event = events.getValue();
        assertThat(event.eventType()).isEqualTo("WORKSPACE_SUSPENDED_BLOCK");
        assertThat(event.workspaceId()).isEqualTo("ws-1");
        assertThat(event.payload())
                .containsEntry("plane", "mcp")
                .containsEntry("reason", "under_review")
                .containsEntry("operation", "tools/call")
                .containsEntry("tool_name", "fs__read")
                .containsEntry("api_key_id", "key-1")
                .containsEntry("auth_method", "api_key")
                .containsEntry("trace_id", "trace-9");
        assertThat(event.payload().values()).doesNotContain(rawKey);
    }

    @Test
    void aListCallIsRecordedWithItsMethodAndAManualReasonWhenNoneIsSet() throws Exception {
        workspaceIs(WorkspaceStatus.SUSPENDED, null);

        call("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(events.capture());
        assertThat(events.getValue().payload())
                .containsEntry("operation", "tools/list")
                .containsEntry("reason", "manual")
                .doesNotContainKey("tool_name");
    }

    @Test
    void aCallFromAnActiveWorkspaceWritesNone() throws Exception {
        workspaceIs(WorkspaceStatus.ACTIVE, null);

        call("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        verify(chain).doFilter(any(), any());
        verify(auditWriter, never()).write(any());
    }

    @Test
    void aFailedAuditWriteDoesNotChangeTheRefusal() throws Exception {
        workspaceIs(WorkspaceStatus.SUSPENDED, null);
        doThrow(new IllegalStateException("down")).when(auditWriter).write(any());

        MockHttpServletResponse resp = call("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        assertThat(resp.getStatus()).isEqualTo(403);
        assertThat(resp.getContentAsString()).contains("Workspace is suspended");
    }
}
