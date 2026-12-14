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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.Test;

import java.util.Map;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Tier-2 (slice) test for the central A2A audit + metering filter. Mocks the writer + hop
 * repo and asserts the emitted event types, the metering row, the deny path, and — critically —
 * that a DELEGATED token is recorded only by fingerprint, never raw.
 */
class A2aAuditFilterTest {

    private final A2aAuditWriter writer = mock(A2aAuditWriter.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final A2aAuditFilter filter = new A2aAuditFilter(writer, hops);

    private A2aRequest request() {
        return A2aRequest.builder()
                .workspaceId("t1").principal("user@acme").apiKeyId("k1").sourceAgentId("a").targetAgentId("b")
                .skill("summarize").operation("message/send").sessionId("s1").traceId("tr1")
                .policyDecision("ALLOW")
                .build();
    }

    @Test
    void success_emitsIntentAndResult_andRecordsHop() {
        A2aResponse ok = A2aResponse.builder().httpStatus(200).responseBytes(64).build();
        filter.filter(request(), req -> ok);

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .containsExactly("A2A_HOP_INTENT", "A2A_HOP_RESULT");

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().isError()).isFalse();
        assertThat(hop.getValue().getHttpStatus()).isEqualTo(200);
        assertThat(hop.getValue().getPolicyDecision()).isEqualTo("ALLOW");
        // The key id is recorded beside the principal, on the hop row and the intent event.
        assertThat(hop.getValue().getApiKeyId()).isEqualTo("k1");
        assertThat(events.getAllValues().get(0).payload()).containsEntry("api_key_id", "k1");
    }

    /** A hop whose row the spool cannot keep is not answered as a success. */
    @Test
    void aHopWhoseRowTheSpoolCannotKeepIsNotAnswered() {
        A2aHopRepository full = mock(A2aHopRepository.class);
        org.mockito.Mockito.doThrow(new com.dvarahq.gateway.core.localstore.RecordNotKeptException("spool full", null))
                .when(full).save(org.mockito.ArgumentMatchers.any());
        A2aAuditFilter recording = new A2aAuditFilter(writer, full);
        A2aResponse ok = A2aResponse.builder().httpStatus(200).responseBytes(64).build();

        assertThatThrownBy(() -> recording.filter(request(), req -> ok))
                .isInstanceOf(com.dvarahq.gateway.core.localstore.RecordNotKeptException.class);
    }

    /** Any other failure to save the row is logged, as before, and the hop is answered. */
    @Test
    void anyOtherFailureToSaveTheHopRowStillAnswersTheHop() {
        A2aHopRepository broken = mock(A2aHopRepository.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("database down"))
                .when(broken).save(org.mockito.ArgumentMatchers.any());
        A2aResponse ok = A2aResponse.builder().httpStatus(200).responseBytes(64).build();

        assertThat(new A2aAuditFilter(writer, broken).filter(request(), req -> ok)).isSameAs(ok);
    }

    /** Stack finding: a peer's own refusal (a drained agent runtime) is named on the denied hop's event. */
    @Test
    void aPeersProblemCodeAndMessageAreOnTheDeniedHop() {
        filter.filter(request(), req -> A2aResponse.builder().httpStatus(503).errorCode("A2A_UPSTREAM_ERROR")
                .upstreamError(Map.of("message", "This runtime is draining", "data", Map.of("code", "RUNTIME_DRAINING")))
                .build());
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues().get(1).payload()).containsEntry("error_code", "A2A_UPSTREAM_ERROR")
                .containsEntry("upstream_code", "RUNTIME_DRAINING")
                .containsEntry("upstream_message", "This runtime is draining");
    }

    /** Every hop event names the caller's A2A version, where it came from, and the version sent to the peer. */
    @Test
    void everyHopEventNamesBothVersions() {
        A2aRequest request = request();
        request.setProtocolVersion("0.3");
        request.setProtocolVersionSource("header");
        request.setResolvedAgent(com.dvarahq.gateway.core.a2a.A2aAgent.builder().agentId("b").build());
        filter.filter(request, req -> A2aResponse.builder().httpStatus(403).errorCode("A2A_POLICY_DENIED").build());

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .containsExactly("A2A_HOP_INTENT", "A2A_HOP_DENIED");
        assertThat(events.getAllValues()).allSatisfy(e -> assertThat(e.payload())
                .containsEntry("a2a_version", "0.3")
                .containsEntry("a2a_version_source", "header")
                .containsEntry("peer_a2a_version", "0.3"));
    }

    @Test
    void returnedErrorResponse_emitsDenied_recordsErrorHop() {
        // Policy DENY / PII BLOCK short-circuit by RETURNING a 4xx (not throwing).
        A2aResponse denied = A2aResponse.builder().httpStatus(403).errorCode("A2A_POLICY_DENIED").build();
        A2aResponse out = filter.filter(request(), req -> denied);
        assertThat(out.getHttpStatus()).isEqualTo(403);

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .containsExactly("A2A_HOP_INTENT", "A2A_HOP_DENIED");

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().isError()).isTrue();
        assertThat(hop.getValue().getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
        assertThat(hop.getValue().getHttpStatus()).isEqualTo(403);
    }

    @Test
    void governanceRejection_emitsDenied_recordsErrorHop_andRethrows() {
        A2aFilterChain deny = req -> {
            throw new GatewayException("A2A_POLICY_DENIED", "blocked");
        };

        assertThatThrownBy(() -> filter.filter(request(), deny))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_DENIED"));

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .containsExactly("A2A_HOP_INTENT", "A2A_HOP_DENIED");

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().isError()).isTrue();
        assertThat(hop.getValue().getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
    }

    @Test
    void hop_capturesContextId_preferringResponseTaskResult_overRequestMessage() {
        // Request carries params.message.contextId; response Task carries result.contextId → response wins.
        A2aRequest req = request();
        req.setParams(java.util.Map.of("message", java.util.Map.of("contextId", "ctx-from-request")));
        A2aResponse ok = A2aResponse.builder().httpStatus(200)
                .body(java.util.Map.of("contextId", "ctx-from-response", "id", "task-1")).build();

        filter.filter(req, r -> ok);

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().getContextId()).isEqualTo("ctx-from-response");
    }

    @Test
    void hop_fallsBackToRequestMessageContextId_whenResponseHasNone() {
        A2aRequest req = request();
        req.setParams(java.util.Map.of("message", java.util.Map.of("contextId", "ctx-from-request")));
        A2aResponse ok = A2aResponse.builder().httpStatus(200).build();   // no body / no contextId

        filter.filter(req, r -> ok);

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().getContextId()).isEqualTo("ctx-from-request");
    }

    @Test
    void delegatedHop_recordsTokenByFingerprintOnly_neverRaw() {
        String rawToken = "super-secret-obo-token-value";
        A2aAgent delegated = A2aAgent.builder().agentId("b").authMode(A2aAuthMode.DELEGATED).build();
        A2aRequest req = request();
        req.setResolvedAgent(delegated);
        req.setDelegatedToken(rawToken);

        filter.filter(req, r -> A2aResponse.builder().httpStatus(200).build());

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        List<AuditEvent> all = events.getAllValues();

        AuditEvent delegationEvent = all.stream()
                .filter(e -> "A2A_DELEGATION_RECORDED".equals(e.eventType())).findFirst().orElseThrow();
        String fp = String.valueOf(delegationEvent.payload().get("delegated_token_fingerprint"));
        assertThat(fp).startsWith("sha256:").doesNotContain(rawToken);
        // and no event payload anywhere leaks the raw token
        assertThat(all).noneSatisfy(e ->
                assertThat(e.payload().toString()).contains(rawToken));
        assertThat(all).extracting(AuditEvent::eventType)
                .containsExactly("A2A_HOP_INTENT", "A2A_DELEGATION_RECORDED", "A2A_HOP_RESULT");
        // A bearer token is not verified, and the record says so.
        assertThat(delegationEvent.payload()).containsEntry("delegation", "unverified");
    }

    /**
     * A hop with a verifiable chain is not recorded here by a token fingerprint (it has no bearer token):
     * the chain's check at 430 records it with the verified digest. The events after that check carry the verified
     * chain; the intent, written before it, does not.
     */
    @Test
    void chainHop_isNotRecordedByFingerprint_andItsOutcomeCarriesTheVerifiedChain() {
        A2aRequest req = request();
        req.setResolvedAgent(A2aAgent.builder().agentId("b").authMode(A2aAuthMode.DELEGATED).build());
        req.setDelegationChainHeader("DvaraDeleg W10");
        com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation verified =
                new com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation("refund-worker",
                        List.of(new com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation.Grant(
                                "dvara-a2a-skill", "payments-eu", "refund")),
                        List.of("b"), "digest-abc", 2, List.of(), "orchestrator");

        filter.filter(req, r -> {
            r.setVerifiedDelegation(verified);   // what the check at 430 stamps
            return A2aResponse.builder().httpStatus(200).build();
        });

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        List<AuditEvent> all = events.getAllValues();
        assertThat(all).extracting(AuditEvent::eventType).containsExactly("A2A_HOP_INTENT", "A2A_HOP_RESULT");
        assertThat(all.get(0).payload()).doesNotContainKey("verified_delegation_digest");
        assertThat(all.get(1).payload()).containsEntry("verified_delegation_digest", "digest-abc")
                .containsEntry("verified_delegation_depth", 2)
                .containsEntry("verified_delegation_subject", "refund-worker");
        assertThat(all).noneSatisfy(e -> assertThat(e.payload().toString()).contains("DvaraDeleg"));

        // The hop row keeps the same provenance, and never the header.
        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        A2aHopRecord row = hop.getValue();
        assertThat(row.getVerifiedDelegationDigest()).isEqualTo("digest-abc");
        assertThat(row.getVerifiedDelegationDepth()).isEqualTo(2);
        assertThat(row.getVerifiedDelegationRootIssuer()).isEqualTo("orchestrator");
        assertThat(row.getVerifiedDelegationSubject()).isEqualTo("refund-worker");
        assertThat(row.getVerifiedDelegationAudience()).containsExactly("b");
        assertThat(row.getVerifiedDelegationGrants()).containsExactly("payments-eu · refund");
        assertThat(row.toString()).doesNotContain("DvaraDeleg");
    }

    /** A hop with no verified chain (none, or a refused one) leaves every provenance field of its row null. */
    @Test
    void hopWithoutAVerifiedChain_hasNoProvenanceOnItsRow() {
        A2aRequest req = request();
        req.setDelegationChainHeader("DvaraDeleg W10");   // refused at 430: nothing is stamped

        filter.filter(req, r -> A2aResponse.builder().httpStatus(403).build());

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        A2aHopRecord row = hop.getValue();
        assertThat(row.getVerifiedDelegationDigest()).isNull();
        assertThat(row.getVerifiedDelegationDepth()).isNull();
        assertThat(row.getVerifiedDelegationRootIssuer()).isNull();
        assertThat(row.getVerifiedDelegationSubject()).isNull();
        assertThat(row.getVerifiedDelegationAudience()).isNull();
        assertThat(row.getVerifiedDelegationGrants()).isNull();
    }

    /** The hop row records the auth it used, so a failure at the peer can be diagnosed afterwards. */
    @Test
    void hop_recordsTheAuthSchemeItUsed() {
        A2aRequest req = request();
        req.setResolvedAgent(A2aAgent.builder().agentId("b").authScheme(com.dvarahq.gateway.core.a2a.A2aAuthScheme.OAUTH2)
                .authMode(A2aAuthMode.STORED).build());
        req.setResolvedCredential("stored-token");

        filter.filter(req, r -> A2aResponse.builder().httpStatus(401).build());

        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().getAuthScheme()).isEqualTo("OAUTH2");
    }

    // ---- which stored credential a hop used ----

    private A2aHopRecord recordedHop(A2aAuthMode mode, String credential) {
        A2aRequest req = request();
        req.setResolvedAgent(A2aAgent.builder().agentId("b").authMode(mode).build());
        req.setResolvedCredential(credential);
        filter.filter(req, r -> A2aResponse.builder().httpStatus(200).build());
        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        return hop.getValue();
    }

    @Test
    void aStoredCredentialHopRecordsTheSameFingerprintAsTheLlmAndMcpPlanes() {
        A2aHopRecord hop = recordedHop(A2aAuthMode.STORED, "peer-agent-secret-0123456789");

        assertThat(hop.getAuthMode()).isEqualTo("STORED");
        assertThat(hop.getCredentialFingerprint())
                .isEqualTo(com.dvarahq.core.credential.CredentialFingerprint.of("peer-agent-secret-0123456789"))
                .hasSize(24)
                .doesNotContain("peer-agent-secret");
    }

    @Test
    void aDelegatedHopIsMarkedAndCarriesNoFingerprint() {
        A2aHopRecord hop = recordedHop(A2aAuthMode.DELEGATED, "user-own-token-abcdefghijkl");

        assertThat(hop.getAuthMode()).isEqualTo("DELEGATED");
        assertThat(hop.getCredentialFingerprint())
                .as("the caller's own token is not a stored credential and is not indexed as one")
                .isNull();
    }

    @Test
    void aHopThatSentNoCredentialSaysSoAndHasNoFingerprint() {
        A2aHopRecord hop = recordedHop(A2aAuthMode.STORED, null);

        assertThat(hop.getAuthScheme()).isEqualTo("NONE");
        assertThat(hop.getCredentialFingerprint()).isNull();
    }

    /** A control that acted on the hop's missing skill is recorded, with the reason and the outcome. */
    @Test
    void aControlActingOnAMissingSkill_writesSkillUnresolved_beforeTheOutcome() {
        A2aRequest request = A2aRequest.builder().workspaceId("t1").sourceAgentId("a").targetAgentId("billing")
                .operation("message/send").skillResolution(com.dvarahq.gateway.core.a2a.A2aSkillResolution.ABSENT)
                .params(java.util.Map.of("message", java.util.Map.of("parts", List.of()))).build();
        filter.filter(request, req -> {
            req.noteSkillUnresolved("policy:p1/rule-0");
            return A2aResponse.builder().httpStatus(403).errorCode("A2A_POLICY_DENIED").build();
        });

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .containsExactly("A2A_HOP_INTENT", "A2A_SKILL_UNRESOLVED", "A2A_HOP_DENIED");
        assertThat(events.getAllValues().get(1).payload())
                .containsEntry("skill_resolution", "ABSENT")
                .containsEntry("skills_named", List.of())
                .containsEntry("controls", List.of("policy:p1/rule-0"))
                .containsEntry("error_code", "A2A_POLICY_DENIED")
                .containsEntry("target_agent_id", "billing");
    }

    /** A hop whose skill no control needed writes no such event. */
    @Test
    void aHopNoControlActedOn_writesNoSkillUnresolved() {
        filter.filter(request(), req -> A2aResponse.builder().httpStatus(200).build());
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(writer, org.mockito.Mockito.atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType).doesNotContain("A2A_SKILL_UNRESOLVED");
    }
}
