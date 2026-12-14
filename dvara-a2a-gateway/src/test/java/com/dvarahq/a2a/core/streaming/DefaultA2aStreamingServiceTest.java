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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit test for the A2A streaming governance orchestration. */
class DefaultA2aStreamingServiceTest {

    private A2aCallerAuthenticator authenticator;
    private A2aAgentRepository agentRepository;
    private A2aPolicyEngine policyEngine;
    private A2aLoopDetector loopDetector;
    private A2aSessionTracker sessionTracker;
    private A2aAuditWriter auditWriter;
    private A2aHopRepository hopRepository;
    private A2aStreamingConnector connector;
    private DefaultA2aStreamingService service;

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
        loopDetector = mock(A2aLoopDetector.class);
        sessionTracker = mock(A2aSessionTracker.class);
        auditWriter = mock(A2aAuditWriter.class);
        hopRepository = mock(A2aHopRepository.class);
        connector = mock(A2aStreamingConnector.class);
        service = new DefaultA2aStreamingService(authenticator, agentRepository, secretProvider,
                policyEngine, FAKE_PII, loopDetector, sessionTracker, auditWriter, hopRepository,
                connector, new A2aStreamingProperties());

        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId("t1").name("ci-key").build());
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(
                Optional.of(A2aAgent.builder().agentId("researcher").workspaceId("t1")
                        .endpointUrl("https://researcher.example.com/a2a")
                        .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build()));
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        when(loopDetector.evaluate(any())).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        when(sessionTracker.isKilled(anyString(), anyString())).thenReturn(false);
    }

    private A2aRequest request(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "text");
        part.put("text", text);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("parts", new ArrayList<>(List.of(part)));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().targetAgentId("researcher").principal("raw-key")
                .operation("message/stream").params(params).sessionId("s1").traceId("tr1").build();
    }

    private List<String> auditTypes() {
        ArgumentCaptor<AuditEvent> c = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.atLeast(1)).write(c.capture());
        return c.getAllValues().stream().map(AuditEvent::eventType).toList();
    }

    @Test
    void happyPath_emitsIntent_opensStream_andSummarizesOnEnd() {
        when(connector.openStream(any())).thenReturn(List.of(
                A2aStreamEvent.of("{\"result\":{\"message\":{\"parts\":[{\"text\":\"hi\"}]}}}")).iterator());

        Iterator<A2aStreamEvent> stream = service.openStream(request("hello"));
        // drain
        while (stream.hasNext()) stream.next();

        assertThat(auditTypes()).contains("A2A_HOP_INTENT", "A2A_STREAM_SUMMARY");
        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hopRepository).save(hop.capture());
        // The key's id beside its name, on the hop row and the intent event.
        assertThat(hop.getValue().getPrincipal()).isEqualTo("ci-key");
        assertThat(hop.getValue().getApiKeyId()).isEqualTo("k1");
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.atLeast(1)).write(events.capture());
        assertThat(events.getAllValues()).filteredOn(e -> "A2A_HOP_INTENT".equals(e.eventType()))
                .singleElement().satisfies(e -> assertThat(e.payload()).containsEntry("api_key_id", "k1"));
        verify(connector).openStream(any());
    }

    /**
     * The hop row's response size is the bytes read from the peer, not the number of events. Three events of
     * different sizes: event count 3, bytes the sum of their UTF-8 lengths. The summary keeps the event count.
     */
    /**
     * A stream names the task its events belong to and records its part, so a later {@code tasks/resubscribe}
     * of that task on this pod is a continuation of it, not a new hop.
     */
    /**
     * The stream's hop row is saved when the stream reports its end, before the caller's stream is closed; a
     * row the spool cannot keep surfaces there, so the controller ends the stream with an error instead of closing it
     * as a whole answer.
     */
    @Test
    void aStreamWhoseHopRowCannotBeKeptDoesNotEndCleanly() {
        org.mockito.Mockito.doThrow(new com.dvarahq.gateway.core.localstore.RecordNotKeptException("spool full", null))
                .when(hopRepository).save(any());
        when(connector.openStream(any())).thenReturn(List.of(
                A2aStreamEvent.of("{\"result\":{\"message\":{\"parts\":[{\"text\":\"hi\"}]}}}")).iterator());

        Iterator<A2aStreamEvent> stream = service.openStream(request("hello"));
        stream.next();

        org.assertj.core.api.Assertions.assertThatThrownBy(stream::hasNext)
                .isInstanceOf(com.dvarahq.gateway.core.localstore.RecordNotKeptException.class);
    }

    @Test
    void aStreamRecordsItsTaskPartForALaterResume() {
        A2aTaskStreamLedger ledger = new A2aTaskStreamLedger();
        service.setTaskLedger(ledger);
        when(connector.openStream(any())).thenReturn(List.of(A2aStreamEvent.of(
                "{\"result\":{\"kind\":\"artifact-update\",\"taskId\":\"task-77\",\"artifact\":{\"parts\":"
                        + "[{\"kind\":\"text\",\"text\":\"hi\"}]}}}")).iterator());

        Iterator<A2aStreamEvent> stream = service.openStream(request("hello"));
        while (stream.hasNext()) stream.next();

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.atLeast(1)).write(events.capture());
        AuditEvent summary = events.getAllValues().stream()
                .filter(e -> "A2A_STREAM_SUMMARY".equals(e.eventType())).findFirst().orElseThrow();
        assertThat(summary.payload()).containsEntry("task_id", "task-77").containsEntry("task_part", 1);
        assertThat(ledger.find("t1", "researcher", "task-77")).get().satisfies(t -> {
            assertThat(t.parts()).isEqualTo(1);
            assertThat(t.summaryEventIds()).containsExactly(summary.eventId());
        });
    }

    @Test
    void aStreamHopRecordsTheBytesReadNotTheEventCount() {
        List<String> data = List.of(
                "{\"result\":{\"status\":\"working\"}}",
                "{\"result\":{\"message\":{\"parts\":[{\"text\":\"Lisbon, 3 days, \u20ac1,420\"}]}}}",
                "{\"result\":{\"status\":\"completed\"}}");
        long expectedBytes = data.stream()
                .mapToLong(d -> d.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        when(connector.openStream(any())).thenReturn(data.stream().map(A2aStreamEvent::of).iterator());

        Iterator<A2aStreamEvent> stream = service.openStream(request("hello"));
        while (stream.hasNext()) stream.next();

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hopRepository).save(hop.capture());
        assertThat(hop.getValue().getResponseBytes()).isEqualTo(expectedBytes).isNotEqualTo(3L);
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, org.mockito.Mockito.atLeast(1)).write(events.capture());
        assertThat(events.getAllValues()).filteredOn(e -> "A2A_STREAM_SUMMARY".equals(e.eventType()))
                .singleElement().satisfies(e -> assertThat(e.payload()).containsEntry("event_count", 3));
    }

    // ---- the signed delegation chain on the streaming doorway ----------------------------------------

    private com.dvarahq.a2a.core.delegation.A2aDelegationSigner delegationKey() {
        return com.dvarahq.a2a.core.delegation.A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    }

    private void withDelegation() {
        // Observe mode: these tests are about carrying the chain. The same agent twice is a cycle the guard
        // would refuse in enforce mode; A2aDelegationGuardTest covers that.
        var properties = new com.dvarahq.a2a.core.delegation.A2aDelegationProperties();
        properties.setMode(com.dvarahq.gateway.core.a2a.A2aDelegationMode.OBSERVE);
        service.setDelegation(new com.dvarahq.a2a.core.delegation.A2aDelegation(delegationKey(), properties, auditWriter));
    }

    @Test
    void aStreamedHopMintsForwardsAndVerifiesTheChain() {
        withDelegation();
        when(connector.openStream(any())).thenAnswer(inv -> List.of(A2aStreamEvent.of("{\"result\":{}}")).iterator());

        Iterator<A2aStreamEvent> first = service.openStream(request("hello"));
        while (first.hasNext()) first.next();
        ArgumentCaptor<A2aRequest> sent = ArgumentCaptor.forClass(A2aRequest.class);
        verify(connector).openStream(sent.capture());
        String token = sent.getValue().getOutboundDelegation();
        assertThat(delegationKey().verify(token).chain().labels()).containsExactly("researcher::");

        // The peer returns the chain on its own call through the gateway.
        A2aRequest back = request("again");
        back.setDelegationToken(token);
        Iterator<A2aStreamEvent> second = service.openStream(back);
        while (second.hasNext()) second.next();
        verify(connector, org.mockito.Mockito.times(2)).openStream(sent.capture());
        assertThat(sent.getValue().getDelegation().depth()).isEqualTo(1);
        assertThat(delegationKey().verify(sent.getValue().getOutboundDelegation()).chain().labels())
                .containsExactly("researcher::", "researcher::");
    }

    @Test
    void aStreamedHopWithAChainThatDoesNotVerifyIsRefusedAndRecorded() {
        withDelegation();
        A2aRequest forged = request("hello");
        forged.setDelegationToken(com.dvarahq.a2a.core.delegation.A2aDelegationSigner.fromSecrets("other-key-0123456789abcdef-0123456789", null)
                .sign(com.dvarahq.gateway.core.a2a.A2aDelegationChain.root("t1", "s1", com.dvarahq.gateway.core.a2a.A2aDelegationChain.Hop.of("planner", "plan"),
                        java.time.Instant.now().getEpochSecond(), 900)));

        assertThatThrownBy(() -> service.openStream(forged))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID"));

        verify(connector, org.mockito.Mockito.never()).openStream(any());
        assertThat(auditTypes()).contains("A2A_DELEGATION_CHAIN_INVALID", "A2A_HOP_DENIED");
        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hopRepository).save(hop.capture());
        assertThat(hop.getValue().getErrorCode()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID");
    }

    /** Every stream hop row said latency 0. It is the time from opening the stream to its last event. */
    @Test
    void aStreamHopRecordsHowLongTheStreamRan() {
        Iterator<A2aStreamEvent> slow = new Iterator<>() {
            boolean sent;
            @Override public boolean hasNext() { return !sent; }
            @Override public A2aStreamEvent next() {
                try {
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                sent = true;
                return A2aStreamEvent.of("{\"result\":{\"message\":{\"parts\":[{\"text\":\"hi\"}]}}}");
            }
        };
        when(connector.openStream(any())).thenReturn(slow);

        Iterator<A2aStreamEvent> stream = service.openStream(request("hello"));
        while (stream.hasNext()) stream.next();

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hopRepository).save(hop.capture());
        assertThat(hop.getValue().getLatencyMs()).isGreaterThanOrEqualTo(50L);
    }

    @Test
    void runtimeUsesSharedPostureAndNativeEngine() {
        AtomicInteger enforcementCalls = new AtomicInteger();
        var posture = new com.dvarahq.core.enforcement.StreamingPosture(
                true, com.dvarahq.core.pii.PiiAction.LOG, Map.of(), false,
                com.dvarahq.core.guardrail.GuardrailAction.LOG, 1.0, false,
                com.dvarahq.core.guardrail.GuardrailAction.LOG, List.of());
        com.dvarahq.core.enforcement.StreamingEnforcementEngine engine =
                (document, resolved, workspace) -> {
                    enforcementCalls.incrementAndGet();
                    assertThat(resolved).isEqualTo(posture);
                    return com.dvarahq.core.enforcement.EnforcementResult.allowed(document);
                };
        var nativeService = new DefaultA2aStreamingService(authenticator, agentRepository,
                mock(SecretProvider.class), policyEngine, FAKE_PII, loopDetector, sessionTracker,
                auditWriter, hopRepository, connector, new A2aStreamingProperties(), engine,
                (workspace, sources) -> posture, event -> { },
                com.dvarahq.core.enforcement.StreamingEnforcementTelemetry.NOOP);
        when(connector.openStream(any())).thenReturn(List.of(A2aStreamEvent.of(
                "{\"result\":{\"message\":{\"parts\":[{\"text\":\"hi\"}]}}}")).iterator());

        Iterator<A2aStreamEvent> stream = nativeService.openStream(request("hello"));
        while (stream.hasNext()) stream.next();

        assertThat(enforcementCalls).hasValue(1);
    }

    @Test
    void postureResolutionFailure_failsBeforeThePeerStreamOpens() {
        // Pinned as fail-closed: the posture is resolved BEFORE the peer stream is
        // opened, so a workspace lookup that throws never leaves a peer connection behind.
        var nativeService = new DefaultA2aStreamingService(authenticator, agentRepository,
                mock(SecretProvider.class), policyEngine, FAKE_PII, loopDetector, sessionTracker,
                auditWriter, hopRepository, connector, new A2aStreamingProperties(),
                (document, posture, workspace) -> com.dvarahq.core.enforcement.EnforcementResult.allowed(document),
                (workspace, sources) -> { throw new IllegalStateException("settings store unreachable"); },
                event -> { }, com.dvarahq.core.enforcement.StreamingEnforcementTelemetry.NOOP);

        assertThatThrownBy(() -> nativeService.openStream(request("hello")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("settings store unreachable");
        verify(connector, never()).openStream(any());
    }

    @Test
    void authInvalid_throwsBeforeStreamOpens() {
        when(authenticator.authenticate(anyString()))
                .thenThrow(new GatewayException("A2A_AUTH_INVALID", "bad key"));
        assertThatThrownBy(() -> service.openStream(request("hi")))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AUTH_INVALID"));
        verify(connector, never()).openStream(any());
    }

    @Test
    void agentNotFound_throws() {
        when(agentRepository.findByAgentIdAndWorkspaceId("ghost", "t1")).thenReturn(Optional.empty());
        A2aRequest req = request("hi");
        req.setTargetAgentId("ghost");
        assertThatThrownBy(() -> service.openStream(req))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AGENT_NOT_FOUND"));
        verify(connector, never()).openStream(any());
    }

    @Test
    void policyDeny_emitsDenied_recordsHop_andThrows() {
        when(policyEngine.evaluate(any())).thenReturn(A2aPolicyDecision.deny("nope"));
        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_DENIED"));
        assertThat(auditTypes()).contains("A2A_HOP_INTENT", "A2A_HOP_DENIED");
        verify(hopRepository).save(any(A2aHopRecord.class));
        verify(connector, never()).openStream(any());
    }

    /** A policy that cannot be compiled, or any evaluation failure, refuses the stream closed. */
    @Test
    void policyEvaluationFailure_refusesClosed_emitsDenied_recordsHop() {
        for (RuntimeException failure : new RuntimeException[] {
                new GatewayException("A2A_POLICY_ERROR", "policy 'p' cannot be compiled"),
                new IllegalStateException("repository unavailable")}) {
            org.mockito.Mockito.clearInvocations(auditWriter, hopRepository, connector);
            // doThrow, not when(...): on the second pass the mock is already stubbed to throw, and
            // calling it inside when() would throw during the stubbing itself.
            org.mockito.Mockito.doThrow(failure).when(policyEngine).evaluate(any());
            assertThatThrownBy(() -> service.openStream(request("hi")))
                    .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_ERROR"))
                    .hasMessage("A2A policy evaluation failed");
            assertThat(auditTypes()).contains("A2A_HOP_DENIED");
            verify(hopRepository).save(any(A2aHopRecord.class));
            verify(connector, never()).openStream(any());
        }
    }

    /**
     * An oversized message is refused before policy and the PII scan, whose cost grows faster than
     * the message; audited and recorded as a hop like any other refusal.
     */
    @Test
    void anOversizedMessageIsRefusedBeforePolicyAndThePiiScan() {
        service.setMaxMessageLength(100);
        assertThatThrownBy(() -> service.openStream(request("x".repeat(101))))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_MESSAGE_TOO_LARGE"))
                .hasMessage("Message exceeds maximum length: 101 > 100");
        assertThat(auditTypes()).contains("A2A_HOP_DENIED");
        verify(hopRepository).save(any(A2aHopRecord.class));
        verify(policyEngine, never()).evaluate(any());
        verify(connector, never()).openStream(any());
    }

    @Test
    void aMessageAtTheLimitStreams() {
        service.setMaxMessageLength(100);
        when(connector.openStream(any())).thenReturn(List.<A2aStreamEvent>of().iterator());
        Iterator<A2aStreamEvent> stream = service.openStream(request("x".repeat(100)));
        while (stream.hasNext()) stream.next();
        verify(connector).openStream(any());
    }

    /** {@code a2a.streaming.enabled=false} closes {@code message:stream}; it was read by nothing. */
    @Test
    void theStreamIsRefusedWhenStreamingIsTurnedOff() {
        A2aStreamingProperties off = new A2aStreamingProperties();
        off.setEnabled(false);
        var disabled = new DefaultA2aStreamingService(authenticator, agentRepository, mock(SecretProvider.class),
                policyEngine, FAKE_PII, loopDetector, sessionTracker, auditWriter, hopRepository, connector, off);

        assertThatThrownBy(() -> disabled.openStream(request("hi")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_STREAMING_DISABLED"))
                .hasMessageContaining("message:send");
        verify(connector, never()).openStream(any());
        verify(policyEngine, never()).evaluate(any());
    }

    @Test
    void requestPiiBlock_throwsBeforeStream() {
        assertThatThrownBy(() -> service.openStream(request("please BLOCKME")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_PII_DETECTED"));
        assertThat(auditTypes()).contains("A2A_PII_DETECTED", "A2A_HOP_DENIED");
        verify(connector, never()).openStream(any());
    }

    @Test
    void requestPiiRedact_rewritesOutboundParams_andStreams() {
        when(connector.openStream(any())).thenReturn(List.<A2aStreamEvent>of().iterator());
        A2aRequest req = request("my SECRET token");
        Iterator<A2aStreamEvent> stream = service.openStream(req);
        while (stream.hasNext()) stream.next();

        // outbound message part was redacted before the peer stream opened
        assertThat(req.getParams().toString()).contains("[REDACTED]").doesNotContain("SECRET");
        assertThat(auditTypes()).contains("A2A_PII_DETECTED");
        verify(connector).openStream(any());
    }

    /** A data part in the outbound message is scanned as the unary hop scans it, not sent as it is. */
    @Test
    @SuppressWarnings("unchecked")
    void requestPiiInADataPart_isRedactedBeforeThePeerStreamOpens() {
        when(connector.openStream(any())).thenReturn(List.<A2aStreamEvent>of().iterator());
        A2aRequest req = request("hello");
        Map<String, Object> data = new LinkedHashMap<>(Map.of("card", "my SECRET token", "days", 3));
        ((List<Object>) ((Map<String, Object>) req.getParams().get("message")).get("parts"))
                .add(new LinkedHashMap<>(Map.of("kind", "data", "data", data)));
        Iterator<A2aStreamEvent> stream = service.openStream(req);
        while (stream.hasNext()) stream.next();

        assertThat(data).containsEntry("card", "my [REDACTED] token").containsEntry("days", 3);
        assertThat(auditTypes()).contains("A2A_PII_DETECTED");
        verify(connector).openStream(any());
    }

    /** And BLOCK on a data part refuses the stream before the peer is called, as on a text part. */
    @Test
    @SuppressWarnings("unchecked")
    void requestPiiBlockInADataPart_throwsBeforeStream() {
        A2aRequest req = request("hello");
        ((List<Object>) ((Map<String, Object>) req.getParams().get("message")).get("parts"))
                .add(new LinkedHashMap<>(Map.of("kind", "data", "data", Map.of("note", "please BLOCKME"))));

        assertThatThrownBy(() -> service.openStream(req))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_PII_DETECTED"));
        verify(connector, never()).openStream(any());
    }

    @Test
    void loopDetected_killsSession_andThrows() {
        when(loopDetector.evaluate(any())).thenReturn(A2aLoopDetectionResult.detected("cycle", "A->B->A", "s1"));
        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_LOOP_DETECTED"));
        verify(sessionTracker).killSession("t1", "s1");
        assertThat(auditTypes()).contains("A2A_LOOP_DETECTED", "A2A_HOP_DENIED");
        verify(connector, never()).openStream(any());
    }

    @Test
    void killedSession_throws() {
        when(sessionTracker.isKilled("t1", "s1")).thenReturn(true);
        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_SESSION_KILLED"));
        verify(connector, never()).openStream(any());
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
    void doorway_aKeyWithoutA2aSend_isRefusedBeforeTheStreamOpens() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of("a2a:read"), com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE), PASSING, PASSING));

        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_SCOPE_DENIED"));
        verify(connector, never()).openStream(any());
    }

    @Test
    void doorway_aSuspendedWorkspace_isRefusedBeforeTheStreamOpens() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of(), com.dvarahq.core.workspace.WorkspaceStatus.SUSPENDED), PASSING, PASSING));

        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_WORKSPACE_SUSPENDED"));
        verify(connector, never()).openStream(any());
    }

    @Test
    void doorway_aHopOverTheCap_isDeniedAndRecorded() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of(), com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE),
                refusing("A2A_CAP_EXCEEDED", 402), PASSING));

        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_CAP_EXCEEDED"));
        verify(connector, never()).openStream(any());
        org.assertj.core.api.Assertions.assertThat(auditTypes())
                .contains(com.dvarahq.a2a.core.audit.A2aAuditEvents.HOP_DENIED);
    }

    @Test
    void doorway_aHopTheReviewerDenies_neverReachesThePeer() {
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                authFor(List.of(), com.dvarahq.core.workspace.WorkspaceStatus.ACTIVE),
                PASSING, refusing("A2A_APPROVAL_DENIED", 403)));

        assertThatThrownBy(() -> service.openStream(request("hi")))
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(codeOf(e)).isEqualTo("A2A_APPROVAL_DENIED"));
        verify(connector, never()).openStream(any());
    }
}
