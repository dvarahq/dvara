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
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpPolicyFilterTest {

    private PolicyEngine policyEngine;
    private AuditWriter auditWriter;
    private McpPolicyFilter filter;
    private McpFilterChain chain;

    @BeforeEach
    void setUp() {
        policyEngine = mock(PolicyEngine.class);
        auditWriter = mock(AuditWriter.class);
        filter = new McpPolicyFilter(policyEngine, auditWriter, ObservationRegistry.NOOP);
        chain = req -> McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    }

    @Test
    void policyAllows_chainContinuesAndPolicyDecisionSet() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.ALLOW);

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/call")
                .toolName("read_file")
                .body(Map.of("path", "/data/public/file.txt"))
                .traceId("trace-1")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getPolicyDecision()).isEqualTo("ALLOW");
        verify(auditWriter, never()).write(any());
    }

    @Test
    void policyDenies_returns403AndWritesAuditEvent() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.deny("Write operations not allowed", "policy-1", "rule-1"));

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/call")
                .toolName("write_file")
                .traceId("trace-2")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("MCP_POLICY_DENIED");
        assertThat(response.getErrorMessage()).isEqualTo("Write operations not allowed");
        // The decision is on the request for a denial too; it was null, which left the denied call's row blank.
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(captor.capture());

        AuditEvent event = captor.getValue();
        assertThat(event.eventType()).isEqualTo("MCP_POLICY_DENIED");
        assertThat(event.workspaceId()).isEqualTo("t1");
        assertThat(event.payload()).containsEntry("server_id", "filesystem");
        assertThat(event.payload()).containsEntry("tool_name", "write_file");
        assertThat(event.payload()).containsEntry("policy_decision", "DENY");
        assertThat(event.payload()).containsEntry("policy_id", "policy-1");
        assertThat(event.payload()).containsEntry("rule_id", "rule-1");
    }

    @Test
    void toolsListOperation_noToolName_evaluatedWithNullTool() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.ALLOW);

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/list")
                .traceId("trace-3")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getPolicyDecision()).isEqualTo("ALLOW");

        ArgumentCaptor<PolicyContext> ctxCaptor = ArgumentCaptor.forClass(PolicyContext.class);
        ArgumentCaptor<ChatRequest> reqCaptor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(policyEngine).evaluate(ctxCaptor.capture(), reqCaptor.capture());

        assertThat(ctxCaptor.getValue().attributes()).doesNotContainKey("mcp.tool_name");
        assertThat(reqCaptor.getValue().getMetadata()).doesNotContainKey("mcp.tool_name");
    }

    @Test
    void policyContextCarriesTheKeyIdAndNeverTheKeyItself() {
        // PolicyContext specifies the key's opaque id, and the LLM plane passes one. This plane
        // passed McpRequest.getApiKey() — the live credential its own class keeps out of toString —
        // into a record that prints every component.
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.ALLOW);

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/call")
                .toolName("read_file")
                .apiKey("dvara_sk_live_supersecretvalue")
                .apiKeyId("key-1")
                .build();

        filter.filter(request, chain);

        ArgumentCaptor<PolicyContext> ctxCaptor = ArgumentCaptor.forClass(PolicyContext.class);
        verify(policyEngine).evaluate(ctxCaptor.capture(), any(ChatRequest.class));

        assertThat(ctxCaptor.getValue().apiKey()).isEqualTo("key-1");
        assertThat(ctxCaptor.getValue().toString()).doesNotContain("dvara_sk_live_supersecretvalue");
    }

    @Test
    void policyEngineException_returns500Error() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenThrow(new RuntimeException("Policy engine failure"));

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/call")
                .toolName("read_file")
                .traceId("trace-4")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(500);
        assertThat(response.getErrorCode()).isEqualTo("MCP_POLICY_ERROR");
    }

    @Test
    void resolvedServerTags_includedInPolicyContext() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.ALLOW);

        McpServer server = McpServer.builder()
                .serverId("filesystem")
                .tags(List.of("production", "data"))
                .build();

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/call")
                .toolName("read_file")
                .resolvedServer(server)
                .traceId("trace-5")
                .build();

        filter.filter(request, chain);

        ArgumentCaptor<PolicyContext> ctxCaptor = ArgumentCaptor.forClass(PolicyContext.class);
        verify(policyEngine).evaluate(ctxCaptor.capture(), any(ChatRequest.class));

        assertThat(ctxCaptor.getValue().attributes())
                .containsEntry("mcp.server_tags", List.of("production", "data"));
    }

    /** A tool call carries the tool's four risk hints in force, from the catalog, with MCP's defaults. */
    @Test
    void theCalledToolsRiskHintsAreInThePolicyContext() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.ALLOW);
        McpServer server = McpServer.builder().serverId("db").toolCatalog(List.of(
                com.dvarahq.gateway.core.mcp.McpToolDefinition.builder().name("drop_table")
                        .annotations(java.util.Map.of("readOnlyHint", false, "openWorldHint", false)).build()))
                .build();

        filter.filter(McpRequest.builder().serverId("db").workspaceId("t1").operation("tools/call")
                .toolName("drop_table").resolvedServer(server).traceId("trace-6").build(), chain);
        filter.filter(McpRequest.builder().serverId("db").workspaceId("t1").operation("tools/call")
                .toolName("not_in_catalog").resolvedServer(server).traceId("trace-7").build(), chain);
        filter.filter(McpRequest.builder().serverId("db").workspaceId("t1").operation("tools/list")
                .resolvedServer(server).traceId("trace-8").build(), chain);

        ArgumentCaptor<PolicyContext> ctxCaptor = ArgumentCaptor.forClass(PolicyContext.class);
        verify(policyEngine, org.mockito.Mockito.times(3)).evaluate(ctxCaptor.capture(), any(ChatRequest.class));
        assertThat(ctxCaptor.getAllValues().get(0).attributes()).containsEntry("mcp.tool_annotations",
                java.util.Map.of("readOnlyHint", false, "destructiveHint", true, "idempotentHint", false,
                        "openWorldHint", false));
        // A tool the catalog does not hold is read with the cautious defaults.
        assertThat(ctxCaptor.getAllValues().get(1).attributes()).containsEntry("mcp.tool_annotations",
                java.util.Map.of("readOnlyHint", false, "destructiveHint", true, "idempotentHint", false,
                        "openWorldHint", true));
        assertThat(ctxCaptor.getAllValues().get(2).attributes()).doesNotContainKey("mcp.tool_annotations");
    }

    @Test
    void policyDenyWithNullReason_usesDefaultMessage() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.deny(null));

        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("t1")
                .operation("tools/call")
                .toolName("write_file")
                .traceId("trace-6")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorMessage()).isEqualTo("Request denied by policy");
    }

    @Test
    void orderIs500() {
        assertThat(filter.order()).isEqualTo(500);
    }

    /**
     * A governance exception thrown by a *downstream* filter (e.g. AGENT_LOOP_DETECTED
     * from the loop-detection filter) must propagate as-is — NOT be masked as MCP_POLICY_ERROR.
     * Before the fix, chain.doFilter ran inside the policy-eval try/catch, so every downstream
     * throwable became a generic 500 policy error. Complements policyEngineException_returns500Error,
     * which proves that our *own* policy-eval failure still maps to MCP_POLICY_ERROR.
     */
    @Test
    void downstreamGovernanceException_propagates_notMaskedAsPolicyError() {
        when(policyEngine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.ALLOW);
        McpFilterChain throwingChain = req -> {
            throw new com.dvarahq.core.exception.GatewayException("AGENT_LOOP_DETECTED", "loop detected");
        };
        McpRequest request = McpRequest.builder()
                .serverId("filesystem").workspaceId("t1").operation("tools/call")
                .toolName("read_file").traceId("trace-loop").build();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> filter.filter(request, throwingChain))
                .isInstanceOf(com.dvarahq.core.exception.GatewayException.class);
    }

    @Test
    void policySeesHowTheCallerAuthenticated() {
        org.mockito.ArgumentCaptor<PolicyContext> contexts = org.mockito.ArgumentCaptor.forClass(PolicyContext.class);
        when(policyEngine.evaluate(contexts.capture(), any(ChatRequest.class))).thenReturn(PolicyDecision.ALLOW);

        filter.filter(McpRequest.builder().serverId("s").workspaceId("t1").operation("tools/call")
                .authMethod("oauth").authIssuer("https://as.example.com").build(), chain);

        assertThat(contexts.getValue().attributes())
                .containsEntry("mcp.auth.method", "oauth")
                .containsEntry("mcp.auth.issuer", "https://as.example.com");
    }

    /** A policy can require arguments that were validated against the tool's input schema. */
    @Test
    void policySeesWhetherTheArgumentsWereSchemaValidated() {
        org.mockito.ArgumentCaptor<PolicyContext> contexts = org.mockito.ArgumentCaptor.forClass(PolicyContext.class);
        when(policyEngine.evaluate(contexts.capture(), any(ChatRequest.class))).thenReturn(PolicyDecision.ALLOW);

        filter.filter(McpRequest.builder().serverId("s").workspaceId("t1").operation("tools/call")
                .argumentsSchemaValid(Boolean.TRUE).build(), chain);

        assertThat(contexts.getValue().attributes()).containsEntry("mcp.args.schema_valid", true);
    }
}
