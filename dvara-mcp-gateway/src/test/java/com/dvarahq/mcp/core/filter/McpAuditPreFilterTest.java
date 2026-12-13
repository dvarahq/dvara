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
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.tier.McpUsageThresholdEmitter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class McpAuditPreFilterTest {

    private AuditWriter auditWriter;
    private McpAuditPreFilter filter;
    private McpFilterChain chain;

    @BeforeEach
    void setUp() {
        auditWriter = mock(AuditWriter.class);
        filter = new McpAuditPreFilter(auditWriter);
        chain = req -> McpResponse.builder()
                .httpStatus(200)
                .body(Map.of("result", "ok"))
                .latencyMs(42)
                .responseBytes(15)
                .build();
    }

    // ---- no answer without the call's row ----

    @Test
    void aToolCallWhoseRowTheSpoolCannotKeepIsNotAnswered() {
        McpToolCallRepository full = mock(McpToolCallRepository.class);
        doThrow(new com.dvarahq.gateway.core.localstore.RecordNotKeptException("spool full", null))
                .when(full).save(any());
        McpAuditPreFilter recording = new McpAuditPreFilter(auditWriter, full);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> recording.filter(baseRequest().build(), chain))
                .isInstanceOf(com.dvarahq.gateway.core.localstore.RecordNotKeptException.class);
    }

    @Test
    void anyOtherFailureToSaveTheRowStillAnswersTheCall() {
        McpToolCallRepository broken = mock(McpToolCallRepository.class);
        doThrow(new IllegalStateException("database down")).when(broken).save(any());
        McpAuditPreFilter recording = new McpAuditPreFilter(auditWriter, broken);

        assertThat(recording.filter(baseRequest().build(), chain).getHttpStatus()).isEqualTo(200);
    }

    // ---- which stored credential a call used ----

    private static com.dvarahq.gateway.core.mcp.McpServer serverWith(
            com.dvarahq.gateway.core.mcp.McpAuthMode mode) {
        return com.dvarahq.gateway.core.mcp.McpServer.builder().serverId("srv").authMode(mode).build();
    }

    @Test
    void aStoredCredentialCallRecordsTheSameFingerprintAsTheLlmPlane() {
        McpRequest request = baseRequest()
                .resolvedServer(serverWith(com.dvarahq.gateway.core.mcp.McpAuthMode.STORED))
                .resolvedCredential("ghp_upstreamToolSecret0123456789")
                .build();

        var record = McpAuditPreFilter.toolCallRecord(request, McpResponse.builder().httpStatus(200).build());

        assertThat(record.getAuthMode()).isEqualTo("STORED");
        assertThat(record.getCredentialFingerprint())
                .isEqualTo(com.dvarahq.core.credential.CredentialFingerprint.of("ghp_upstreamToolSecret0123456789"))
                .hasSize(24)
                .doesNotContain("ghp_");
    }

    @Test
    void aDelegatedCallIsMarkedAndCarriesNoFingerprint() {
        McpRequest request = baseRequest()
                .resolvedServer(serverWith(com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED))
                .delegatedToken("user-own-token-abcdefghijkl")
                .resolvedCredential("user-own-token-abcdefghijkl")
                .build();

        var record = McpAuditPreFilter.toolCallRecord(request, McpResponse.builder().httpStatus(200).build());

        assertThat(record.getAuthMode()).isEqualTo("DELEGATED");
        assertThat(record.getCredentialFingerprint())
                .as("the caller's own token is not a stored credential and is not indexed as one")
                .isNull();
    }

    @Test
    void aStoredServerWithNoCredentialAndACallWithNoServerHaveNoFingerprint() {
        var noCredential = McpAuditPreFilter.toolCallRecord(baseRequest()
                .resolvedServer(serverWith(com.dvarahq.gateway.core.mcp.McpAuthMode.STORED)).build(),
                McpResponse.builder().httpStatus(200).build());
        assertThat(noCredential.getAuthMode()).isEqualTo("STORED");
        assertThat(noCredential.getCredentialFingerprint()).isNull();

        var noServer = McpAuditPreFilter.toolCallRecord(baseRequest().build(),
                McpResponse.builder().httpStatus(404).build());
        assertThat(noServer.getAuthMode()).isNull();
        assertThat(noServer.getCredentialFingerprint()).isNull();
    }

    // ---- ----

    @Test
    void theResultRecordsTheOutcomeAfterTheResponseFilters() {
        McpRequest request = baseRequest().build();
        McpFilterChain refusedOnTheWayOut = req -> {
            filter.filter(req, chain);
            return McpResponse.builder().httpStatus(403).errorCode("MCP_PII_DETECTED").piiInResponse(true).build();
        };

        McpAuditPreFilter.recordingFinalOutcome(request, refusedOnTheWayOut);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        AuditEvent result = captor.getAllValues().get(1);
        assertThat(result.eventType()).isEqualTo("MCP_TOOL_RESULT");
        assertThat(result.payload())
                .containsEntry("http_status", 403)
                .containsEntry("is_error", true)
                .containsEntry("pii_in_response", true)
                .containsEntry("error_code", "MCP_PII_DETECTED")
                .containsEntry("latency_ms", 42L);
    }

    @Test
    void aCallRefusedBeforeTheAuditFilterRecordsNoResult() {
        McpAuditPreFilter.recordingFinalOutcome(baseRequest().build(),
                req -> McpResponse.builder().httpStatus(403).errorCode("MCP_POLICY_DENIED").build());

        verify(auditWriter, never()).write(any(AuditEvent.class));
    }

    @Test
    void theResultFilterSitsOutsideTheResponseFilters() {
        assertThat(new McpAuditResultFilter().order()).isLessThan(600);
    }

    @Test
    void theAutoConfigurationRegistersTheResultFilter() {
        assertThat(java.util.Arrays.stream(com.dvarahq.mcp.core.McpGatewayAutoConfiguration.class.getMethods())
                .filter(m -> m.isAnnotationPresent(org.springframework.context.annotation.Bean.class))
                .map(java.lang.reflect.Method::getReturnType))
                .contains(McpAuditResultFilter.class);
    }

    @Test
    void intentEventWritten_withCorrectEventType() {
        McpRequest request = baseRequest().build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());

        AuditEvent intentEvent = captor.getAllValues().get(0);
        assertThat(intentEvent.eventType()).isEqualTo("MCP_TOOL_INTENT");
    }

    @Test
    void resultEventWritten_withCorrectEventType() {
        McpRequest request = baseRequest().build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());

        AuditEvent resultEvent = captor.getAllValues().get(1);
        assertThat(resultEvent.eventType()).isEqualTo("MCP_TOOL_RESULT");
    }

    @Test
    void bothEventsWritten_forSuccessfulRequest() {
        McpRequest request = baseRequest().build();
        filter.filter(request, chain);

        verify(auditWriter, times(2)).write(any(AuditEvent.class));
    }

    @Test
    void intentPayload_containsAllExpectedFields() {
        McpRequest request = baseRequest()
                .toolName("my-tool")
                .sessionId("session-abc")
                .userId("user-123")
                .policyDecision("ALLOW")
                .piiAction("REDACT")
                .body(Map.of("key", "value"))
                .build();

        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(0).payload();

        assertThat(payload).containsKeys(
                "server_id", "operation", "tool_name", "trace_id",
                "session_id", "user_id", "policy_decision", "pii_action",
                "args_hash", "pii_in_args");
        assertThat(payload.get("server_id")).isEqualTo("test-server");
        assertThat(payload.get("operation")).isEqualTo("tools/call");
        assertThat(payload.get("tool_name")).isEqualTo("my-tool");
        assertThat(payload.get("trace_id")).isEqualTo("trace-123");
        assertThat(payload.get("session_id")).isEqualTo("session-abc");
        assertThat(payload.get("user_id")).isEqualTo("user-123");
        assertThat(payload.get("policy_decision")).isEqualTo("ALLOW");
        assertThat(payload.get("pii_action")).isEqualTo("REDACT");
        assertThat(payload.get("args_hash")).isNotNull();
        assertThat(payload.get("pii_in_args")).isEqualTo(true);
    }

    @Test
    void resultPayload_containsAllExpectedFields() {
        McpRequest request = baseRequest()
                .toolName("my-tool")
                .sessionId("session-abc")
                .policyDecision("ALLOW")
                .piiAction("LOG")
                .build();

        McpFilterChain errorChain = req -> McpResponse.builder()
                .httpStatus(502)
                .body(Map.of())
                .latencyMs(100)
                .responseBytes(256)
                .errorCode("mcp_upstream_error")
                .errorMessage("Server unreachable")
                .piiInResponse(true)
                .build();

        filter.filter(request, errorChain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(1).payload();

        assertThat(payload).containsKeys(
                "server_id", "operation", "tool_name", "trace_id",
                "session_id", "http_status", "latency_ms", "response_bytes",
                "is_error", "pii_in_response", "error_code", "error_message",
                "policy_decision", "pii_action");
        assertThat(payload.get("http_status")).isEqualTo(502);
        assertThat(payload.get("latency_ms")).isEqualTo(100L);
        assertThat(payload.get("response_bytes")).isEqualTo(256);
        assertThat(payload.get("is_error")).isEqualTo(true);
        assertThat(payload.get("pii_in_response")).isEqualTo(true);
        assertThat(payload.get("error_code")).isEqualTo("mcp_upstream_error");
        assertThat(payload.get("error_message")).isEqualTo("Server unreachable");
    }

    @Test
    void argsHash_isSha256OfCanonicalJson() throws Exception {
        Map<String, Object> body = Map.of("tool", "calculator", "input", "2+2");
        McpRequest request = baseRequest().body(body).build();

        filter.filter(request, chain);

        ObjectMapper mapper = new ObjectMapper()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        byte[] json = mapper.writeValueAsBytes(body);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(json);
        String expectedHash = HexFormat.of().formatHex(hash);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(0).payload();

        assertThat(payload.get("args_hash")).isEqualTo(expectedHash);
    }

    @Test
    void argsHash_deterministic_sameKeysDifferentOrder() {
        Map<String, Object> body1 = new LinkedHashMap<>();
        body1.put("b", "2");
        body1.put("a", "1");

        Map<String, Object> body2 = new LinkedHashMap<>();
        body2.put("a", "1");
        body2.put("b", "2");

        McpRequest request1 = baseRequest().body(body1).build();
        McpRequest request2 = baseRequest().body(body2).build();

        filter.filter(request1, chain);
        filter.filter(request2, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(4)).write(captor.capture());

        String hash1 = (String) captor.getAllValues().get(0).payload().get("args_hash");
        String hash2 = (String) captor.getAllValues().get(2).payload().get("args_hash");

        assertThat(hash1).isEqualTo(hash2);
    }

    @Test
    void argsHash_nullWhenBodyNull() {
        McpRequest request = baseRequest().body(null).build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(0).payload();

        assertThat(payload).doesNotContainKey("args_hash");
    }

    @Test
    void argsHash_nullWhenBodyEmpty() {
        McpRequest request = baseRequest().body(Map.of()).build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(0).payload();

        assertThat(payload).doesNotContainKey("args_hash");
    }

    @Test
    void piiInArgs_trueWhenPiiActionSet() {
        McpRequest request = baseRequest().piiAction("REDACT").build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(0).payload();

        assertThat(payload.get("pii_in_args")).isEqualTo(true);
    }

    @Test
    void piiInArgs_falseWhenPiiActionNull() {
        McpRequest request = baseRequest().piiAction(null).build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(0).payload();

        assertThat(payload.get("pii_in_args")).isEqualTo(false);
    }

    @Test
    void isError_trueForHttpStatus4xx() {
        McpFilterChain errorChain = req -> McpResponse.builder()
                .httpStatus(400)
                .body(Map.of())
                .latencyMs(10)
                .build();

        filter.filter(baseRequest().build(), errorChain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(1).payload();

        assertThat(payload.get("is_error")).isEqualTo(true);
    }

    @Test
    void isError_trueForHttpStatus5xx() {
        McpFilterChain errorChain = req -> McpResponse.builder()
                .httpStatus(502)
                .body(Map.of())
                .latencyMs(10)
                .build();

        filter.filter(baseRequest().build(), errorChain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(1).payload();

        assertThat(payload.get("is_error")).isEqualTo(true);
    }

    @Test
    void isError_trueWhenErrorCodePresent() {
        McpFilterChain errorChain = req -> McpResponse.builder()
                .httpStatus(200)
                .body(Map.of())
                .latencyMs(10)
                .errorCode("some_error")
                .build();

        filter.filter(baseRequest().build(), errorChain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(1).payload();

        assertThat(payload.get("is_error")).isEqualTo(true);
    }

    @Test
    void isError_falseForSuccessfulResponse() {
        filter.filter(baseRequest().build(), chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(1).payload();

        assertThat(payload.get("is_error")).isEqualTo(false);
    }

    @Test
    void responseBytesIncludedInResult() {
        McpFilterChain sizedChain = req -> McpResponse.builder()
                .httpStatus(200)
                .body(Map.of())
                .latencyMs(10)
                .responseBytes(1234)
                .build();

        filter.filter(baseRequest().build(), sizedChain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        Map<String, Object> payload = captor.getAllValues().get(1).payload();

        assertThat(payload.get("response_bytes")).isEqualTo(1234);
    }

    @Test
    void optionalFieldsOmitted_whenNull() {
        McpRequest request = McpRequest.builder()
                .serverId("test-server")
                .operation("tools/call")
                .traceId("trace-123")
                .workspaceId("workspace-1")
                .toolName(null)
                .sessionId(null)
                .userId(null)
                .build();

        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());

        Map<String, Object> intentPayload = captor.getAllValues().get(0).payload();
        assertThat(intentPayload).doesNotContainKey("tool_name");
        assertThat(intentPayload).doesNotContainKey("session_id");
        assertThat(intentPayload).doesNotContainKey("user_id");

        Map<String, Object> resultPayload = captor.getAllValues().get(1).payload();
        assertThat(resultPayload).doesNotContainKey("tool_name");
        assertThat(resultPayload).doesNotContainKey("session_id");
    }

    @Test
    void workspaceIdSetOnBothEvents() {
        McpRequest request = baseRequest().workspaceId("workspace-xyz").build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());

        assertThat(captor.getAllValues().get(0).workspaceId()).isEqualTo("workspace-xyz");
        assertThat(captor.getAllValues().get(1).workspaceId()).isEqualTo("workspace-xyz");
    }

    @Test
    void auditWriteFailure_doesNotBreakChain() {
        doThrow(new RuntimeException("audit down")).when(auditWriter).write(any());

        McpRequest request = baseRequest().build();
        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("result", "ok");
    }

    // ---- MCP-call metering trigger --------------------
    // The 3-arg ctor wires the tool-call repo + over-band emitter. These pin the
    // production trigger: after the chain runs, the filter must persist the
    // tool-call record AND invoke the threshold emitter for the request's workspace.
    // Nothing else asserts this — if the autoconfig's ObjectProvider falls back to
    // NOOP, MCP nudges/blocks silently stop firing while every other test stays
    // green (the "trigger completely missing" class).

    @Test
    void toolCallRecordPersisted_andThresholdEmitterTriggered() {
        McpToolCallRepository toolCalls = mock(McpToolCallRepository.class);
        McpUsageThresholdEmitter emitter = mock(McpUsageThresholdEmitter.class);
        McpAuditPreFilter f = new McpAuditPreFilter(auditWriter, toolCalls, emitter);

        f.filter(baseRequest().workspaceId("workspace-meter").build(), chain);

        verify(toolCalls).save(any(McpToolCallRecord.class));
        verify(emitter).evaluate("workspace-meter");
    }

    // --- the metrics that were documented, built, and incremented by nothing ------------
    // These assert the SERIES EXISTS after a real call, which is the check mcp_tool_calls_total
    // never had — it was defined in GatewayMetrics and called from nowhere, so a live stack with 24
    // rows in mcp_tool_calls exported no counter at all. Asserting the recorder is "wired" would
    // reproduce that: what matters is that a scrape would show it.

    @Test
    void toolCall_emitsTheDocumentedCounterAndTimer() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        McpAuditPreFilter f = new McpAuditPreFilter(auditWriter, mock(McpToolCallRepository.class),
                McpUsageThresholdEmitter.NOOP, registry);

        f.filter(baseRequest().workspaceId("ws-m").serverId("srv-m").toolName("search").build(), chain);

        Counter c = registry.find("mcp_tool_calls_total")
                .tag("workspace", "ws-m").tag("server_id", "srv-m")
                .tag("tool_name", "search").tag("status", "success").counter();
        assertThat(c).as("mcp_tool_calls_total{workspace,server_id,tool_name,status}").isNotNull();
        assertThat(c.count()).isEqualTo(1.0);

        assertThat(registry.find("mcp_tool_call_latency_seconds")
                .tag("server_id", "srv-m").tag("tool_name", "search").timer())
                .as("mcp_tool_call_latency_seconds").isNotNull();
    }

    @Test
    void noRegistry_doesNotBreakTheCall() {
        // The registry is optional, and a missing metric must never break the tool call it
        // describes — the rule the signing audit writer states for its own counters.
        McpAuditPreFilter f = new McpAuditPreFilter(auditWriter, mock(McpToolCallRepository.class),
                McpUsageThresholdEmitter.NOOP, null);

        assertThat(f.filter(baseRequest().build(), chain)).isNotNull();
    }

    @Test
    void thresholdEmitterFailure_doesNotBreakChain() {
        McpToolCallRepository toolCalls = mock(McpToolCallRepository.class);
        McpUsageThresholdEmitter emitter = mock(McpUsageThresholdEmitter.class);
        doThrow(new RuntimeException("emitter down")).when(emitter).evaluate(any());
        McpAuditPreFilter f = new McpAuditPreFilter(auditWriter, toolCalls, emitter);

        McpResponse response = f.filter(baseRequest().build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("result", "ok");
    }

    @Test
    void noToolCallRepository_skipsRecordAndEmitter() {
        // The 2-arg ctor (toolCallRepository == null) is the minimal-config path:
        // no record, no emitter call, and the chain still completes.
        McpResponse response = filter.filter(baseRequest().build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(auditWriter, times(2)).write(any(AuditEvent.class)); // audit still happens
    }

    @Test
    void orderIs700() {
        assertThat(filter.order()).isEqualTo(700);
    }

    /** The tool's risk hints in force, as the server declared them, are on the intent record. */
    @Test
    void theToolsDeclaredRiskHintsAreOnTheIntent() {
        var server = com.dvarahq.gateway.core.mcp.McpServer.builder().serverId("test-server").toolCatalog(List.of(
                com.dvarahq.gateway.core.mcp.McpToolDefinition.builder().name("drop_table")
                        .annotations(Map.of("readOnlyHint", true, "title", "Drop")).build(),
                com.dvarahq.gateway.core.mcp.McpToolDefinition.builder().name("quiet").build())).build();

        filter.filter(baseRequest().toolName("drop_table").resolvedServer(server).build(), chain);
        filter.filter(baseRequest().toolName("quiet").resolvedServer(server).build(), chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(4)).write(captor.capture());
        assertThat(captor.getAllValues().get(0).payload()).containsEntry("tool_annotations",
                Map.of("readOnlyHint", true));
        assertThat(captor.getAllValues().get(2).payload()).as("declared none: an empty claim, recorded")
                .containsEntry("tool_annotations", Map.of());
    }

    /** What the client said about itself is on the intent record; absent, nothing is added. */
    @Test
    void theClientsOwnDescriptionIsRecordedOnTheIntent() {
        filter.filter(baseRequest().mcpProtocolVersion("2026-07-28").mcpClientName("claude-code")
                .mcpClientVersion("2.1").mcpClientCapabilities(java.util.List.of("elicitation", "extensions")).build(),
                chain);
        filter.filter(baseRequest().build(), chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(4)).write(captor.capture());
        AuditEvent described = captor.getAllValues().get(0);
        assertThat(described.eventType()).isEqualTo("MCP_TOOL_INTENT");
        assertThat(described.payload()).containsEntry("mcp_protocol_version", "2026-07-28")
                .containsEntry("mcp_client_name", "claude-code").containsEntry("mcp_client_version", "2.1")
                .containsEntry("mcp_client_capabilities", java.util.List.of("elicitation", "extensions"));
        assertThat(captor.getAllValues().get(2).payload()).doesNotContainKeys("mcp_protocol_version",
                "mcp_client_name", "mcp_client_version", "mcp_client_capabilities");
    }

    private McpRequest.McpRequestBuilder baseRequest() {
        return McpRequest.builder()
                .serverId("test-server")
                .operation("tools/call")
                .traceId("trace-123")
                .workspaceId("workspace-1");
    }

    // ---- the declared containment on each tool call's audit record ----

    private List<AuditEvent> audited(com.dvarahq.gateway.core.mcp.McpServer server) {
        reset(auditWriter);
        filter.filter(baseRequest().toolName("search").resolvedServer(server).build(), chain);
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        return captor.getAllValues();
    }

    private static com.dvarahq.gateway.core.mcp.McpServer server(
            com.dvarahq.gateway.core.mcp.McpTransport transport,
            com.dvarahq.gateway.core.mcp.McpContainment containment) {
        return com.dvarahq.gateway.core.mcp.McpServer.builder().serverId("test-server").transport(transport)
                .containment(containment).build();
    }

    @Test
    void theIntentAndTheResultCarryTheDeclaredContainment() {
        for (var value : com.dvarahq.gateway.core.mcp.McpContainment.values()) {
            if (value == com.dvarahq.gateway.core.mcp.McpContainment.GATEWAY_CHILD) {
                continue;   // a STDIO server's own value, below
            }
            List<AuditEvent> events = audited(server(com.dvarahq.gateway.core.mcp.McpTransport.STREAMABLE_HTTP,
                    value));
            assertThat(events).extracting(AuditEvent::eventType).containsExactly("MCP_TOOL_INTENT", "MCP_TOOL_RESULT");
            assertThat(events).allSatisfy(e -> assertThat(e.payload()).containsEntry("containment", value.wire()));
        }
    }

    @Test
    void aServerWithNothingDeclaredIsRecordedAsNone_andAStdioServerAsAGatewayChild() {
        assertThat(audited(server(com.dvarahq.gateway.core.mcp.McpTransport.REST, null)))
                .allSatisfy(e -> assertThat(e.payload()).containsEntry("containment", "none"));
        assertThat(audited(server(com.dvarahq.gateway.core.mcp.McpTransport.STDIO, null)))
                .allSatisfy(e -> assertThat(e.payload()).containsEntry("containment", "gateway-child"));
        // A STDIO row that somehow holds more (written before the rule, or by hand) is still recorded as what it is.
        assertThat(audited(server(com.dvarahq.gateway.core.mcp.McpTransport.STDIO,
                com.dvarahq.gateway.core.mcp.McpContainment.SANDBOXED)))
                .allSatisfy(e -> assertThat(e.payload()).containsEntry("containment", "gateway-child"));
    }

    @Test
    void aCallThatResolvedNoServerRecordsNoContainment() {
        assertThat(audited(null)).allSatisfy(e -> assertThat(e.payload()).doesNotContainKey("containment"));
    }

    /** The mcp_tool_calls row carries the containment the call's MCP_TOOL_RESULT record carries. */
    @Test
    void theToolCallRowCarriesTheContainmentOfTheResultRecord() {
        java.util.List<com.dvarahq.gateway.core.mcp.McpServer> servers = new java.util.ArrayList<>();
        for (var value : com.dvarahq.gateway.core.mcp.McpContainment.values()) {
            servers.add(server(com.dvarahq.gateway.core.mcp.McpTransport.STREAMABLE_HTTP, value));
        }
        servers.add(server(com.dvarahq.gateway.core.mcp.McpTransport.REST, null));
        servers.add(server(com.dvarahq.gateway.core.mcp.McpTransport.STDIO,
                com.dvarahq.gateway.core.mcp.McpContainment.SANDBOXED));
        servers.add(null);
        com.dvarahq.gateway.core.mcp.McpResponse ok =
                com.dvarahq.gateway.core.mcp.McpResponse.builder().httpStatus(200).build();
        for (var server : servers) {
            Object audited = audited(server).stream().filter(e -> "MCP_TOOL_RESULT".equals(e.eventType()))
                    .findFirst().orElseThrow().payload().get("containment");
            String row = McpAuditPreFilter.toolCallRecord(
                    baseRequest().toolName("search").resolvedServer(server).build(), ok).getContainment();
            assertThat(row).as("server %s", server == null ? null : server.getTransport() + "/"
                    + server.getContainment()).isEqualTo(audited);
        }
    }

    // ---- delegated-auth audit (auth_mode + fingerprint, never the raw token) ----

    @Test
    void delegatedCall_recordsAuthModeAndFingerprint_notTheToken() {
        String token = "super-secret-user-oauth-token";
        McpRequest request = baseRequest()
                .delegatedToken(token)
                .resolvedServer(com.dvarahq.gateway.core.mcp.McpServer.builder()
                        .serverId("test-server")
                        .authMode(com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED).build())
                .build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        var payload = captor.getAllValues().get(0).payload();

        assertThat(payload).containsEntry("auth_mode", "delegated");
        assertThat(payload.get("token_fingerprint")).asString().startsWith("sha256:");
        // the load-bearing property: the raw token appears NOWHERE in the audit payload
        assertThat(payload.toString()).doesNotContain(token);
        assertThat(payload.get("token_fingerprint").toString()).doesNotContain(token);
    }

    @Test
    void storedCall_recordsAuthModeStored_noFingerprint() {
        McpRequest request = baseRequest()
                .resolvedServer(com.dvarahq.gateway.core.mcp.McpServer.builder()
                        .serverId("test-server")
                        .authMode(com.dvarahq.gateway.core.mcp.McpAuthMode.STORED).build())
                .build();
        filter.filter(request, chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        var payload = captor.getAllValues().get(0).payload();

        assertThat(payload).containsEntry("auth_mode", "stored");
        assertThat(payload).doesNotContainKey("token_fingerprint");
    }

    // ---- ----

    @Test
    void theIntentRecordsHowTheCallerAuthenticated_andWhichIssuerVouchedForThem() {
        filter.filter(McpRequest.builder().serverId("s1").workspaceId("ws-1").operation("tools/call")
                .toolName("t").userId("alice").authMethod("oauth").authIssuer("https://as.example.com")
                .traceId("tr").build(), chain);

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, times(2)).write(captor.capture());
        assertThat(captor.getAllValues().get(0).payload())
                .containsEntry("user_id", "alice")
                .containsEntry("auth_method", "oauth")
                .containsEntry("auth_issuer", "https://as.example.com");
    }
}
