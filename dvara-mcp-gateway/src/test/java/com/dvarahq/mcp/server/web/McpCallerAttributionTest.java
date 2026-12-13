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
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.gateway.core.attribution.CallerAttribution;
import com.dvarahq.gateway.core.cost.BudgetCheckResult;
import com.dvarahq.gateway.core.cost.BudgetEnforcer;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.filter.McpAuditPreFilter;
import com.dvarahq.mcp.core.filter.McpBudgetFilter;
import com.dvarahq.mcp.core.filter.McpPolicyFilter;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A caller names an end user and tags on an MCP tool call (headers or {@code _meta}); they reach the governed
 * request, the budget check, the policy context, the audit events and the {@code mcp_tool_calls} row.
 */
class McpCallerAttributionTest {

    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        gateway = mock(McpGatewayService.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        handler = new DvaraNativeMcpHandler(mock(McpServerRepository.class), gateway, guardrail,
                new JacksonMcpJsonMapperSupplier().get(), mock(VirtualMcpResolver.class), "9.9.9");
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200)
                .body(Map.of("content", java.util.List.of())).build());
    }

    private JSONRPCResponse call(String method, String endUserHeader, String tagsHeader, Map<String, Object> meta) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1");
        ctx.put(DvaraNativeMcpHandler.SESSION_KEY, "sess-9");
        if (endUserHeader != null) ctx.put(DvaraNativeMcpHandler.END_USER_KEY, endUserHeader);
        if (tagsHeader != null) ctx.put(DvaraNativeMcpHandler.TAGS_KEY, tagsHeader);
        Map<String, Object> params = new HashMap<>(Map.of("name", "github__search", "arguments", Map.of("q", "x")));
        if (meta != null) params.put("_meta", meta);
        return handler.handleRequest(McpTransportContext.create(ctx),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 1, params)).block();
    }

    private McpRequest governed() {
        ArgumentCaptor<McpRequest> captor = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("the headers and _meta reach the governed tools/call, the header winning for the same tag")
    void headersAndMetaReachTheGovernedCall() {
        call("tools/call", "cust-42", "tier=gold", Map.of(CallerAttribution.META_TAGS,
                Map.of("tier", "silver", "booking", "B-1042")));

        McpRequest request = governed();
        assertThat(request.getAttribution().endUser()).isEqualTo("cust-42");
        assertThat(request.getAttribution().tags()).containsEntry("tier", "gold").containsEntry("booking", "B-1042");
        assertThat(request.recordedTags()).containsEntry("user", "cust-42").containsEntry("session", "sess-9");
    }

    @Test
    @DisplayName("the end user can come from _meta alone")
    void metaOnly() {
        call("tools/call", null, null, Map.of(CallerAttribution.META_END_USER, "meta-user"));
        assertThat(governed().getAttribution().endUser()).isEqualTo("meta-user");
    }

    @Test
    @DisplayName("a malformed tag is refused with -32602 before anything runs")
    void malformedIsRefused() {
        JSONRPCResponse response = call("tools/call", null, "not a pair", null);

        assertThat(response.error()).isNotNull();
        assertThat(response.error().code()).isEqualTo(-32602);
        assertThat(response.error().message()).contains("key=value");
        assertThat(response.error().data()).isEqualTo(Map.of("dvara_code", DvaraNativeMcpHandler.ATTRIBUTION_INVALID));
        verify(gateway, never()).execute(any());
    }

    @Test
    @DisplayName("a task's later call is refused the same way, so it is never recorded unattributed by mistake")
    void taskCallMalformedIsRefused() {
        JSONRPCResponse response = call(com.dvarahq.mcp.core.tasks.McpTasks.GET, "bad id!", null, null);
        assertThat(response.error().code()).isEqualTo(-32602);
        verify(gateway, never()).execute(any());
    }

    @Test
    @DisplayName("the budget check gets the call's tags, so a cap on one customer stops its tool calls")
    void budgetGetsTheTags() {
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.checkBudget(eq("ws-1"), eq("key-1"), any())).thenReturn(BudgetCheckResult.hardLimitBreached(
                "cap-cust", "Budget 'user = cust-42' exhausted", new BigDecimal("5"), new BigDecimal("5")));
        McpRequest request = McpRequest.builder().workspaceId("ws-1").apiKeyId("key-1").serverId("s")
                .attribution(CallerAttribution.parse("cust-42", null, null)).build();

        McpResponse response = new McpBudgetFilter(enforcer).filter(request, r -> McpResponse.builder()
                .httpStatus(200).build());

        assertThat(response.getHttpStatus()).isEqualTo(402);
        verify(enforcer).checkBudget("ws-1", "key-1", Map.of("user", "cust-42"));
    }

    @Test
    @DisplayName("a call with no tags and no session is checked exactly as before")
    void budgetWithoutTagsIsUnchanged() {
        BudgetEnforcer enforcer = mock(BudgetEnforcer.class);
        when(enforcer.checkBudget("ws-1", "key-1")).thenReturn(BudgetCheckResult.ALLOWED);
        McpRequest request = McpRequest.builder().workspaceId("ws-1").apiKeyId("key-1").serverId("s").build();

        new McpBudgetFilter(enforcer).filter(request, r -> McpResponse.builder().httpStatus(200).build());

        verify(enforcer).checkBudget("ws-1", "key-1");
        verify(enforcer, never()).checkBudget(any(), any(), any());
    }

    @Test
    @DisplayName("policy sees end_user and tags; a denial's audit event and row carry them")
    void policyContextAndDenial() {
        PolicyEngine engine = mock(PolicyEngine.class);
        when(engine.evaluate(any(PolicyContext.class), any(ChatRequest.class)))
                .thenReturn(PolicyDecision.deny("free tier", "p-1", "r-1"));
        AuditWriter audit = mock(AuditWriter.class);
        McpRequest request = McpRequest.builder().workspaceId("ws-1").serverId("s").operation("tools/call")
                .toolName("t").sessionId("sess-9")
                .attribution(CallerAttribution.parse("cust-42", "tier=free", null)).build();

        new McpPolicyFilter(engine, audit, ObservationRegistry.NOOP).filter(request,
                r -> McpResponse.builder().httpStatus(200).build());

        ArgumentCaptor<PolicyContext> ctx = ArgumentCaptor.forClass(PolicyContext.class);
        verify(engine).evaluate(ctx.capture(), any(ChatRequest.class));
        assertThat(ctx.getValue().attributes()).containsEntry(McpPolicyFilter.END_USER_ATTRIBUTE, "cust-42")
                .containsEntry(McpPolicyFilter.TAGS_ATTRIBUTE,
                        Map.of("tier", "free", "user", "cust-42", "session", "sess-9"));
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("MCP_POLICY_DENIED");
        assertThat(event.getValue().payload()).containsEntry("end_user", "cust-42");
    }

    @Test
    @DisplayName("the tool-call row and both audit events carry the recorded tags")
    void rowAndAudit() {
        AuditWriter audit = mock(AuditWriter.class);
        McpRequest request = McpRequest.builder().workspaceId("ws-1").serverId("s").operation("tools/call")
                .toolName("t").sessionId("sess-9")
                .attribution(CallerAttribution.parse("cust-42", "booking=B-1042", null)).build();

        new McpAuditPreFilter(audit).filter(request, r -> McpResponse.builder().httpStatus(200).build());

        Map<String, String> expected = Map.of("booking", "B-1042", "user", "cust-42", "session", "sess-9");
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(2)).write(events.capture());
        assertThat(events.getAllValues()).allSatisfy(e -> assertThat(e.payload())
                .containsEntry("tags", expected).containsEntry("end_user", "cust-42"));
        assertThat(McpAuditPreFilter.toolCallRecord(request, McpResponse.builder().httpStatus(200).build()).getTags())
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("a call that names nothing writes no tags, as before")
    void nothingNamed() {
        McpRequest request = McpRequest.builder().workspaceId("ws-1").serverId("s").operation("tools/call").build();
        assertThat(McpAuditPreFilter.toolCallRecord(request, McpResponse.builder().httpStatus(200).build()).getTags())
                .isNull();
    }

    @Test
    @DisplayName("on the REST surface the two keys are taken out of the _meta the server gets; the rest stays")
    void restMetaIsStrippedBeforeTheServer() {
        Map<String, Object> body = Map.of("arguments", Map.of(), "_meta", Map.of(CallerAttribution.META_END_USER, "c",
                CallerAttribution.META_TAGS, Map.of("k", "v"), "progressToken", "p"));
        assertThat(McpGatewayController.withoutAttributionMeta(body))
                .containsEntry("_meta", Map.of("progressToken", "p")).containsKey("arguments");
        Map<String, Object> only = Map.of("_meta", Map.of(CallerAttribution.META_END_USER, "c"));
        assertThat(McpGatewayController.withoutAttributionMeta(only)).doesNotContainKey("_meta");
        Map<String, Object> none = Map.of("arguments", Map.of());
        assertThat(McpGatewayController.withoutAttributionMeta(none)).isSameAs(none);
    }
}
