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
package com.dvarahq.a2a.core.tasks;

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit test for the A2A task-lifecycle governance. */
class DefaultA2aTaskServiceTest {

    private A2aCallerAuthenticator authenticator;
    private A2aAgentRepository agentRepository;
    private A2aPolicyEngine policyEngine;
    private A2aAuditWriter auditWriter;
    private A2aHopRepository hopRepository;
    private A2aUpstreamConnector upstream;
    private A2aStreamingConnector streamingConnector;
    private DefaultA2aTaskService service;

    private static final PiiEnforcer FAKE_PII = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        // Explicit here so this fake exercises the compatibility constructor with REDACT; the 1.x
        // interface defaults remain intact for binary/source compatibility.
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            return enforceBlob(content, workspaceId);
        }
        @Override public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) { return java.util.List.of(); }
        @Override public com.dvarahq.core.pii.PiiAction resolvedAction(String workspaceId) {
            return com.dvarahq.core.pii.PiiAction.REDACT;
        }
        @Override public String enforceBlob(String content, String workspaceId) {
            if (content.contains("BLOCKME")) throw new GatewayException("PII_DETECTED", "blocked");
            return content.replace("SECRET", "[REDACTED]");
        }
    };

    @BeforeEach
    void setUp() {
        authenticator = mock(A2aCallerAuthenticator.class);
        agentRepository = mock(A2aAgentRepository.class);
        SecretProvider secretProvider = mock(SecretProvider.class);
        policyEngine = mock(A2aPolicyEngine.class);
        auditWriter = mock(A2aAuditWriter.class);
        hopRepository = mock(A2aHopRepository.class);
        upstream = mock(A2aUpstreamConnector.class);
        streamingConnector = mock(A2aStreamingConnector.class);
        service = new DefaultA2aTaskService(authenticator, agentRepository, secretProvider,
                policyEngine, FAKE_PII, auditWriter, hopRepository, upstream, streamingConnector,
                new A2aStreamingProperties());

        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId("t1").name("ci-key").build());
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(
                Optional.of(A2aAgent.builder().agentId("researcher").workspaceId("t1")
                        .endpointUrl("https://researcher.example.com/a2a")
                        .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build()));
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
    }

    private A2aRequest req(String operation, String taskId) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (taskId != null) params.put("id", taskId);
        return A2aRequest.builder().targetAgentId("researcher").principal("raw-key")
                .operation(operation).params(params).sessionId("s1").traceId("tr1").build();
    }

    private A2aResponse taskResponse(String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> part = new LinkedHashMap<>(Map.of("text", text));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("parts", new ArrayList<>(List.of(part))));
        body.put("result", new LinkedHashMap<>(Map.of("id", "t1",
                "status", new LinkedHashMap<>(Map.of("message", message)))));
        return A2aResponse.builder().httpStatus(200).body(body).responseBytes(64).build();
    }

    private List<String> auditTypes() {
        ArgumentCaptor<AuditEvent> c = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.atLeast(1)).write(c.capture());
        return c.getAllValues().stream().map(AuditEvent::eventType).toList();
    }

    @Test
    void tasksGet_forwards_auditsOp_andRecordsHop() {
        when(upstream.filter(any(), any())).thenReturn(taskResponse("done"));
        A2aResponse r = service.execute(req("tasks/get", "t1"));
        assertThat(r.getHttpStatus()).isEqualTo(200);
        assertThat(auditTypes()).contains("A2A_TASK_GET");
        verify(hopRepository).save(any(A2aHopRecord.class));
        verify(upstream).filter(any(), any());
    }

    @Test
    void tasksGet_response_piiRedacted() {
        when(upstream.filter(any(), any())).thenReturn(taskResponse("result is SECRET"));
        A2aResponse r = service.execute(req("tasks/get", "t1"));
        assertThat(r.getBody().toString()).contains("[REDACTED]").doesNotContain("SECRET");
        assertThat(r.isPiiInResponse()).isTrue();
        assertThat(auditTypes()).contains("A2A_TASK_GET", "A2A_PII_DETECTED");
    }

    @Test
    void tasksGet_response_piiBlock_returnsError() {
        when(upstream.filter(any(), any())).thenReturn(taskResponse("leak BLOCKME"));
        A2aResponse r = service.execute(req("tasks/get", "t1"));
        assertThat(r.getHttpStatus()).isEqualTo(400);
        assertThat(r.getErrorCode()).isEqualTo("A2A_PII_DETECTED");
    }

    @Test
    void tasksCancel_forwards_andAudits() {
        when(upstream.filter(any(), any())).thenReturn(
                A2aResponse.builder().httpStatus(200).body(Map.of("result", Map.of("id", "t1"))).build());
        service.execute(req("tasks/cancel", "t1"));
        assertThat(auditTypes()).contains("A2A_TASK_CANCEL");
    }

    @Test
    void tasksList_forwards_andAudits() {
        when(upstream.filter(any(), any())).thenReturn(
                A2aResponse.builder().httpStatus(200).body(Map.of("result", List.of())).build());
        service.execute(req("tasks/list", null));
        assertThat(auditTypes()).contains("A2A_TASK_LIST");
    }

    @Test
    void policyDeny_auditsDenied_recordsHop_andThrows_neverForwards() {
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.deny("nope"));
        assertThatThrownBy(() -> service.execute(req("tasks/get", "t1")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_DENIED"));
        assertThat(auditTypes()).contains("A2A_TASK_GET");
        verify(upstream, never()).filter(any(), any());
        verify(hopRepository).save(any(A2aHopRecord.class));
    }

    /** A policy that cannot be compiled, or any evaluation failure, refuses closed: audited, recorded, 403. */
    @Test
    void policyEvaluationFailure_refusesClosed_auditsAndRecordsHop_neverForwards() {
        for (RuntimeException failure : new RuntimeException[] {
                new GatewayException("A2A_POLICY_ERROR", "policy 'p' cannot be compiled"),
                new IllegalStateException("repository unavailable")}) {
            org.mockito.Mockito.clearInvocations(auditWriter, hopRepository, upstream);
            // doThrow, not when(...): on the second pass the mock is already stubbed to throw, and
            // calling it inside when() would throw during the stubbing itself.
            org.mockito.Mockito.doThrow(failure).when(policyEngine).evaluate(any());
            assertThatThrownBy(() -> service.execute(req("tasks/get", "t1")))
                    .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_ERROR"))
                    .hasMessage("A2A policy evaluation failed");
            assertThat(auditTypes()).contains("A2A_TASK_GET");
            verify(hopRepository).save(any(A2aHopRecord.class));
            verify(upstream, never()).filter(any(), any());
        }
    }

    @Test
    void authInvalid_throwsBeforeForward() {
        when(authenticator.authenticate(anyString()))
                .thenThrow(new GatewayException("A2A_AUTH_INVALID", "bad"));
        assertThatThrownBy(() -> service.execute(req("tasks/get", "t1")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AUTH_INVALID"));
        verify(upstream, never()).filter(any(), any());
    }

    @Test
    void agentNotFound_throws() {
        when(agentRepository.findByAgentIdAndWorkspaceId("ghost", "t1")).thenReturn(Optional.empty());
        A2aRequest r = req("tasks/get", "t1");
        r.setTargetAgentId("ghost");
        assertThatThrownBy(() -> service.execute(r))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AGENT_NOT_FOUND"));
    }

    private A2aRequest pushSet(String url) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        if (url != null) cfg.put("url", url);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", "t1");
        params.put("pushNotificationConfig", cfg);
        return A2aRequest.builder().targetAgentId("researcher").principal("raw-key")
                .operation("tasks/pushNotificationConfig/set").params(params).sessionId("s1").traceId("tr1").build();
    }

    @Test
    void pushConfigSet_publicUrl_ssrfPasses_forwards_andAudits() {
        when(upstream.filter(any(), any())).thenReturn(
                A2aResponse.builder().httpStatus(200).body(Map.of("result", Map.of("id", "t1"))).build());
        A2aResponse r = service.execute(pushSet("https://8.8.8.8/webhook"));
        assertThat(r.getHttpStatus()).isEqualTo(200);
        assertThat(auditTypes()).contains("A2A_PUSH_CONFIG_SET");
        verify(upstream).filter(any(), any());
    }

    @Test
    void pushConfigSet_loopbackUrl_blocked_neverForwards() {
        A2aResponse r = service.execute(pushSet("http://127.0.0.1/webhook"));
        assertThat(r.getHttpStatus()).isEqualTo(400);
        assertThat(r.getErrorCode()).isEqualTo("A2A_PUSH_URL_BLOCKED");
        assertThat(auditTypes()).contains("A2A_PUSH_CONFIG_SET", "A2A_PUSH_URL_BLOCKED");
        verify(upstream, never()).filter(any(), any());
    }

    /** A push callback that is not HTTPS would carry the task's result in clear text. */
    @Test
    void pushConfigSet_httpUrl_blocked_neverForwards() {
        A2aResponse r = service.execute(pushSet("http://8.8.8.8/webhook"));
        assertThat(r.getHttpStatus()).isEqualTo(400);
        assertThat(r.getErrorCode()).isEqualTo("A2A_PUSH_URL_BLOCKED");
        assertThat(r.getErrorMessage()).contains("https");
        verify(upstream, never()).filter(any(), any());
    }

    /** The peer is given a gateway callback, and the caller's answer shows its own webhook. */
    @Test
    @SuppressWarnings("unchecked")
    void pushConfigSet_givesThePeerAGatewayCallback() {
        var properties = new com.dvarahq.a2a.core.push.A2aPushProperties();
        properties.setCallbackBaseUrl("https://gw.example.com");
        service.setPushConfigs(new com.dvarahq.a2a.core.push.A2aPushConfigs(
                com.dvarahq.a2a.core.push.A2aPushCallbacks.fromAuditSecret("test-only-secret-task-service"),
                properties, null));
        ArgumentCaptor<A2aRequest> forwarded = ArgumentCaptor.forClass(A2aRequest.class);
        // The peer echoes the config it was sent, as a copy: restoring the caller's URL must not reach back into
        // what was forwarded.
        when(upstream.filter(forwarded.capture(), any())).thenAnswer(i -> A2aResponse.builder().httpStatus(200)
                .body(new LinkedHashMap<>(Map.of("result", com.dvarahq.core.util.JsonMapper.instance().readValue(
                        com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(
                                ((A2aRequest) i.getArgument(0)).getParams()), Map.class)))).build());

        A2aResponse r = service.execute(pushSet("https://8.8.8.8/webhook"));

        Map<String, Object> sent = (Map<String, Object>) forwarded.getValue().getParams().get("pushNotificationConfig");
        assertThat((String) sent.get("url")).startsWith("https://gw.example.com/a2a/researcher/push:notify/");
        Map<String, Object> echoed = (Map<String, Object>) ((Map<String, Object>) r.getBody().get("result"))
                .get("pushNotificationConfig");
        assertThat(echoed).containsEntry("url", "https://8.8.8.8/webhook");
    }

    /** Without a callback base URL the gateway cannot govern the push, so the config is refused. */
    @Test
    void pushConfigSet_notGovernable_refused_neverForwards() {
        service.setPushConfigs(new com.dvarahq.a2a.core.push.A2aPushConfigs(
                com.dvarahq.a2a.core.push.A2aPushCallbacks.fromAuditSecret("test-only-secret-task-service"),
                new com.dvarahq.a2a.core.push.A2aPushProperties(), null));

        A2aResponse r = service.execute(pushSet("https://8.8.8.8/webhook"));

        assertThat(r.getHttpStatus()).isEqualTo(503);
        assertThat(r.getErrorCode()).isEqualTo("A2A_PUSH_NOT_AVAILABLE");
        verify(upstream, never()).filter(any(), any());
    }

    @Test
    void pushConfigSet_missingConfig_blocked() {
        A2aRequest req = A2aRequest.builder().targetAgentId("researcher").principal("raw-key")
                .operation("tasks/pushNotificationConfig/set")
                .params(new LinkedHashMap<>()).sessionId("s1").traceId("tr1").build();
        A2aResponse r = service.execute(req);
        assertThat(r.getHttpStatus()).isEqualTo(400);
        assertThat(r.getErrorCode()).isEqualTo("A2A_PUSH_URL_BLOCKED");
        verify(upstream, never()).filter(any(), any());
    }

    @Test
    void pushConfigGet_forwards_andAudits() {
        when(upstream.filter(any(), any())).thenReturn(
                A2aResponse.builder().httpStatus(200).body(Map.of("result", Map.of("id", "t1"))).build());
        service.execute(req("tasks/pushNotificationConfig/get", "t1"));
        assertThat(auditTypes()).contains("A2A_PUSH_CONFIG_GET");
    }

    @Test
    void pushConfigSet_policyDenied_neverValidatesOrForwards() {
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.deny("nope"));
        assertThatThrownBy(() -> service.execute(pushSet("http://127.0.0.1/webhook")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_DENIED"));
        verify(upstream, never()).filter(any(), any());
    }

    @Test
    void tasksGet_peerError_skipsResponsePii_recordsErrorHop() {
        when(upstream.filter(any(), any())).thenReturn(A2aResponse.builder()
                .httpStatus(502).errorCode("A2A_UPSTREAM_ERROR")
                .body(Map.of("error", Map.of("message", "peer down"))).build());

        A2aResponse r = service.execute(req("tasks/get", "t1"));
        assertThat(r.getHttpStatus()).isEqualTo(502);
        assertThat(r.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hopRepository).save(hop.capture());
        assertThat(hop.getValue().isError()).isTrue();
        assertThat(hop.getValue().getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
    }

    /** {@code a2a.streaming.enabled=false} closes the streaming doorways; it was read by nothing. */
    @Test
    void resubscribe_isRefusedWhenStreamingIsTurnedOff() {
        A2aStreamingProperties off = new A2aStreamingProperties();
        off.setEnabled(false);
        var disabled = new DefaultA2aTaskService(authenticator, agentRepository, mock(SecretProvider.class),
                policyEngine, FAKE_PII, auditWriter, hopRepository, upstream, streamingConnector, off);

        assertThatThrownBy(() -> disabled.resubscribe(req("tasks/resubscribe", "t1")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_STREAMING_DISABLED"));
        verify(streamingConnector, never()).openStream(any());
        verify(authenticator, never()).authenticate(anyString());
    }

    /** The switch closes streaming only; a unary task call is served as before. */
    @Test
    void aUnaryTaskCallIsServedWhenStreamingIsTurnedOff() {
        A2aStreamingProperties off = new A2aStreamingProperties();
        off.setEnabled(false);
        var disabled = new DefaultA2aTaskService(authenticator, agentRepository, mock(SecretProvider.class),
                policyEngine, FAKE_PII, auditWriter, hopRepository, upstream, streamingConnector, off);
        when(upstream.filter(any(), any())).thenReturn(taskResponse("done"));

        assertThat(disabled.execute(req("tasks/get", "t1")).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void resubscribe_postureResolutionFailure_failsBeforeThePeerStreamOpens() {
        // Pinned as fail-closed, the same rule as the streaming service.
        var nativeService = new DefaultA2aTaskService(authenticator, agentRepository,
                mock(SecretProvider.class), policyEngine, FAKE_PII, auditWriter, hopRepository,
                upstream, streamingConnector, new A2aStreamingProperties(),
                (document, posture, workspace) -> com.dvarahq.core.enforcement.EnforcementResult.allowed(document),
                (workspace, sources) -> { throw new IllegalStateException("settings store unreachable"); },
                event -> { }, com.dvarahq.core.enforcement.StreamingEnforcementTelemetry.NOOP);

        assertThatThrownBy(() -> nativeService.resubscribe(req("tasks/resubscribe", "t1")))
                .isInstanceOf(IllegalStateException.class);
        verify(streamingConnector, never()).openStream(any());
    }

    @Test
    void resubscribe_opensStream_auditsResubscribe_andSummarizes() {
        when(streamingConnector.openStream(any())).thenReturn(List.of(
                A2aStreamEvent.of("{\"result\":{\"status\":\"working\"}}")).iterator());
        Iterator<A2aStreamEvent> stream = service.resubscribe(req("tasks/resubscribe", "t1"));
        while (stream.hasNext()) stream.next();
        assertThat(auditTypes()).contains("A2A_TASK_RESUBSCRIBE", "A2A_STREAM_SUMMARY");
        verify(hopRepository).save(any(A2aHopRecord.class));
    }

    /** A resubscription's hop row records the bytes read from the peer; the summary keeps the event count. */
    @Test
    void resubscribe_recordsTheBytesReadNotTheEventCount() {
        List<String> data = List.of(
                "{\"result\":{\"status\":\"working\"}}",
                "{\"result\":{\"status\":\"completed\",\"note\":\"priced at \u20ac1,420\"}}");
        long expectedBytes = data.stream()
                .mapToLong(d -> d.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        when(streamingConnector.openStream(any())).thenReturn(data.stream().map(A2aStreamEvent::of).iterator());

        Iterator<A2aStreamEvent> stream = service.resubscribe(req("tasks/resubscribe", "t1"));
        while (stream.hasNext()) stream.next();

        org.mockito.ArgumentCaptor<A2aHopRecord> hop = org.mockito.ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hopRepository).save(hop.capture());
        assertThat(hop.getValue().getResponseBytes()).isEqualTo(expectedBytes).isNotEqualTo(2L);
        org.mockito.ArgumentCaptor<com.dvarahq.core.audit.AuditEvent> events =
                org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.atLeast(1)).write(events.capture());
        assertThat(events.getAllValues()).filteredOn(e -> "A2A_STREAM_SUMMARY".equals(e.eventType()))
                .singleElement().satisfies(e -> assertThat(e.payload()).containsEntry("event_count", 2));
    }

    // ---- the chain's controls on this doorway ------------------------------------------------

    private static com.dvarahq.gateway.core.a2a.A2aFilter refusing(String code, int status) {
        return (request, chain) -> com.dvarahq.a2a.core.A2aErrors.error(status, code, code + " refusal");
    }

    private static final com.dvarahq.gateway.core.a2a.A2aFilter PASSING = (request, chain) -> chain.doFilter(request);

    /** The real auth filter over a key with these scopes, in a workspace with this status. */
    private static com.dvarahq.gateway.core.a2a.A2aFilter authFor(List<String> scopes,
                                                                     com.dvarahq.core.workspace.WorkspaceStatus status) {
        com.dvarahq.core.apikey.ApiKeyRepository keys = mock(com.dvarahq.core.apikey.ApiKeyRepository.class);
        com.dvarahq.core.workspace.WorkspaceRepository workspaces = mock(com.dvarahq.core.workspace.WorkspaceRepository.class);
        when(keys.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder().id("k1").workspaceId("t1")
                .name("ci-key").status(com.dvarahq.core.apikey.ApiKeyStatus.ACTIVE).scopes(scopes).build()));
        when(workspaces.findById("t1")).thenReturn(Optional.of(com.dvarahq.core.workspace.Workspace.builder()
                .id("t1").status(status).build()));
        return new com.dvarahq.a2a.core.filter.A2aAuthFilter(keys, workspaces);
    }

    private static String codeOf(Throwable e) {
        return ((GatewayException) e).getCode();
    }

    @Test
    void doorway_aKeyWithoutA2aRead_cannotReadATask() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of("a2a:send"), com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE), PASSING, PASSING));

        assertThatThrownBy(() -> service.execute(req("tasks/get", "t1")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_SCOPE_DENIED"));
        verify(upstream, never()).filter(any(), any());
    }

    @Test
    void doorway_aSuspendedWorkspace_cannotRunTaskOperations() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of(), com.dvarahq.core.workspace.WorkspaceStatus.SUSPENDED), PASSING, PASSING));

        assertThatThrownBy(() -> service.execute(req("tasks/cancel", "t1")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_WORKSPACE_SUSPENDED"));
        verify(upstream, never()).filter(any(), any());
    }

    @Test
    void doorway_aTaskOperationOverTheCap_isRefusedAndRecorded() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of(), com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE),
                refusing("A2A_CAP_EXCEEDED", 402), refusing("A2A_APPROVAL_DENIED", 403)));

        assertThatThrownBy(() -> service.execute(req("tasks/get", "t1")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_CAP_EXCEEDED"));
        verify(upstream, never()).filter(any(), any());
        verify(hopRepository).save(org.mockito.ArgumentMatchers.argThat(h -> h.getHttpStatus() == 402));
    }

    @Test
    void doorway_aTaskOperationIsNotHeldForApproval() {
        when(upstream.filter(any(), any())).thenReturn(A2aResponse.builder().httpStatus(200).build());
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of(), com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE),
                PASSING, refusing("A2A_APPROVAL_DENIED", 403)));

        org.assertj.core.api.Assertions.assertThat(service.execute(req("tasks/get", "t1")).getHttpStatus()).isEqualTo(200);
    }
}
