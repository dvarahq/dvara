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
package com.dvarahq.a2a.core.delegation.verify;

import com.dvarahq.a2a.core.delegation.A2aDelegationProperties;
import com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationAudit;
import com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck;
import com.dvarahq.a2a.core.delegation.block.DelegationBlock;
import com.dvarahq.a2a.core.delegation.block.DelegationChain;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.MapResolver;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.WORKSPACE;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.grant;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The verified-delegation check's outcomes on the A2A plane's own audit chain: a verified chain writes
 * {@code A2A_DELEGATION_VERIFIED} then {@code A2A_DELEGATION_RECORDED} with the verified digest, a refused one writes
 * {@code A2A_DELEGATION_INVALID} with its reason, and no event carries the header, a block or a signature. The
 * design § 12 chain: orchestrator → billing-agent → refund-worker, the leaf granting {@code refund} on
 * {@code payments-eu}.
 */
class A2aVerifiedDelegationAuditTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Agent ORCHESTRATOR = Agent.generate("orchestrator");
    private static final Agent BILLING = Agent.generate("billing-agent");

    private final A2aVerifiedDelegationCheckTest.InMemoryAgents agents =
            new A2aVerifiedDelegationCheckTest.InMemoryAgents();
    private final List<AuditEvent> written = new ArrayList<>();
    private A2aVerifiedDelegationCheck check;

    @BeforeEach
    void setUp() {
        agents.add("payments-eu", null);
        agents.add("refund-worker", null);
        check = new A2aVerifiedDelegationCheck(new MapResolver().pin(ORCHESTRATOR).pin(BILLING), agents,
                new A2aDelegationProperties());
        check.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        check.setListener(new A2aVerifiedDelegationAudit(written::add));
    }

    private static DelegationBlock root() {
        return block(ORCHESTRATOR, claims("orchestrator", "billing-agent", List.of("payments-eu", "payments-us"),
                List.of(grant("payments-*", "*")), null, "blk-1"));
    }

    private static DelegationBlock leaf(DelegationBlock root) {
        return block(BILLING, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(root), "blk-2"));
    }

    private static String exampleHeader() {
        DelegationBlock root = root();
        return DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf(root)));
    }

    private static A2aRequest hop(String header, String skill) {
        return A2aRequest.builder().workspaceId(WORKSPACE).apiKeyId("key-1").principal("billing-app")
                .targetAgentId("payments-eu").operation("message/send").skill(skill)
                .skillResolution(A2aSkillResolution.RESOLVED).sessionId("sess-1").traceId("trace-1")
                .delegationChainHeader(header).build();
    }

    private List<String> types() {
        return written.stream().map(AuditEvent::eventType).toList();
    }

    private AuditEvent event(String type) {
        return written.stream().filter(e -> type.equals(e.eventType())).findFirst()
                .orElseThrow(() -> new AssertionError("no " + type + " in " + types()));
    }

    /** The header, every block and every signature segment: none may appear in any event. */
    private void assertNoTokenBytes(String header) throws Exception {
        List<String> secrets = new ArrayList<>();
        secrets.add(header);
        secrets.add(header.substring(A2aVerifiedDelegationCheck.SCHEME_PREFIX.length()));
        for (String compact : DelegationCodec.decodeHeaderValue(header, 8, 16384)) {
            secrets.add(compact);
            secrets.add(compact.substring(compact.lastIndexOf('.') + 1));   // the signature
        }
        String all = JSON.writeValueAsString(written.stream().map(AuditEvent::payload).toList());
        for (String secret : secrets) {
            assertThat(all).as("no token bytes in the audit events").doesNotContain(secret);
        }
    }

    @Test
    void aVerifiedChain_writesVerifiedThenRecorded_withTheDigestAndTheAttenuationPath() throws Exception {
        String header = exampleHeader();
        A2aRequest request = hop(header, "refund");

        assertThat(check.admit(request)).isEmpty();

        String digest = request.getVerifiedDelegation().chainDigest();
        assertThat(types()).containsExactly("A2A_DELEGATION_VERIFIED", "A2A_DELEGATION_RECORDED");
        AuditEvent verified = event("A2A_DELEGATION_VERIFIED");
        assertThat(verified.workspaceId()).isEqualTo(WORKSPACE);
        Map<String, Object> p = verified.payload();
        assertThat(p).containsEntry("chain_digest", digest).containsEntry("depth", 2)
                .containsEntry("root_issuer", "orchestrator").containsEntry("leaf_subject", "refund-worker")
                .containsEntry("audience", List.of("payments-eu")).containsEntry("target_agent_id", "payments-eu")
                .containsEntry("skill", "refund").containsEntry("api_key_id", "key-1")
                .containsEntry("session_id", "sess-1").containsEntry("trace_id", "trace-1")
                .containsEntry("block_ids", List.of("blk-1", "blk-2"));
        assertThat(p.get("grants")).isEqualTo(List.of(grantMap("payments-eu", "refund")));
        assertThat(p.get("path")).as("each block's grants, root first").isEqualTo(List.of(
                List.of(grantMap("payments-*", "*")), List.of(grantMap("payments-eu", "refund"))));

        Map<String, Object> recorded = event("A2A_DELEGATION_RECORDED").payload();
        assertThat(recorded).containsEntry("delegation", "verified").containsEntry("chain_digest", digest)
                .containsEntry("depth", 2).containsEntry("leaf_subject", "refund-worker")
                .doesNotContainKey("delegated_token_fingerprint");
        assertNoTokenBytes(header);
    }

    @Test
    void aChainTheVerifierRefuses_writesInvalidWithTheReason_andNamesItOnlyByAFingerprint() throws Exception {
        DelegationBlock root = root();
        String leaf = leaf(root).compactString();
        char last = leaf.charAt(leaf.length() - 2);
        String tampered = leaf.substring(0, leaf.length() - 2) + (last == 'A' ? 'B' : 'A')
                + leaf.charAt(leaf.length() - 1);
        String header = A2aVerifiedDelegationCheck.SCHEME_PREFIX + TestDelegations.B64.encodeToString(
                JSON.writeValueAsString(List.of(root.compactString(), tampered)).getBytes(StandardCharsets.UTF_8));
        A2aRequest request = hop(header, "refund");

        assertThat(check.admit(request)).isPresent();

        assertThat(types()).containsExactly("A2A_DELEGATION_INVALID");
        Map<String, Object> p = event("A2A_DELEGATION_INVALID").payload();
        assertThat(p).containsEntry("reason", "bad-sig").containsEntry("target_agent_id", "payments-eu")
                .doesNotContainKeys("chain_digest", "leaf_subject", "root_issuer");
        assertThat(String.valueOf(p.get("header_fingerprint"))).matches("sha256:[0-9a-f]{12}");
        assertNoTokenBytes(header);
    }

    @Test
    void aChainRefusedAfterItVerified_writesInvalidWithTheReasonAndTheVerifiedChain() throws Exception {
        String header = exampleHeader();
        A2aRequest request = hop(header, "void-payment");   // the leaf grants refund only

        assertThat(check.admit(request)).isPresent();

        assertThat(types()).containsExactly("A2A_DELEGATION_INVALID");
        Map<String, Object> p = event("A2A_DELEGATION_INVALID").payload();
        assertThat(p).containsEntry("reason", "not-granted").containsEntry("depth", 2)
                .containsEntry("root_issuer", "orchestrator").containsEntry("leaf_subject", "refund-worker")
                .containsEntry("skill", "void-payment").doesNotContainKey("header_fingerprint");
        assertThat(String.valueOf(p.get("chain_digest"))).isNotBlank();
        assertNoTokenBytes(header);
    }

    /** A bearer token refused under require-verified: INVALID, reason unverified, the token by fingerprint. */
    @Test
    void aBearerTokenRefusedAsUnverified_writesInvalid_andNamesTheTokenOnlyByAFingerprint() throws Exception {
        check.setWorkspaceSettings(id -> new com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings(0, true));
        A2aRequest request = hop(null, "refund");
        request.setDelegatedToken("opaque-obo-token-123");

        assertThat(check.admit(request)).isPresent();

        assertThat(types()).containsExactly("A2A_DELEGATION_INVALID");
        Map<String, Object> p = event("A2A_DELEGATION_INVALID").payload();
        assertThat(p).containsEntry("reason", "unverified").containsEntry("target_agent_id", "payments-eu")
                .doesNotContainKeys("chain_digest", "header_fingerprint");
        assertThat(String.valueOf(p.get("delegated_token_fingerprint"))).matches("sha256:[0-9a-f]{12}");
        assertThat(JSON.writeValueAsString(p)).doesNotContain("opaque-obo-token-123");
    }

    @Test
    void aHopWithNoChain_writesNothing() {
        assertThat(check.admit(hop(null, "refund"))).isEmpty();

        assertThat(written).isEmpty();
    }

    @Test
    void aFailingWriter_neverChangesTheHop() {
        check.setListener(new A2aVerifiedDelegationAudit(event -> {
            throw new IllegalStateException("spool full");
        }));
        A2aRequest request = hop(exampleHeader(), "refund");

        assertThat(check.admit(request)).isEmpty();
        assertThat(request.getVerifiedDelegation()).isNotNull();
    }

    @Test
    void provenance_isStampedOnlyOnAHopWhoseChainVerified() {
        A2aRequest request = hop(exampleHeader(), "refund");
        Map<String, Object> before = new LinkedHashMap<>();
        A2aVerifiedDelegationAudit.stampProvenance(before, request);
        assertThat(before).as("not checked yet").isEmpty();

        check.admit(request);
        Map<String, Object> after = new LinkedHashMap<>();
        A2aVerifiedDelegationAudit.stampProvenance(after, request);

        assertThat(after).containsEntry("verified_delegation_digest", request.getVerifiedDelegation().chainDigest())
                .containsEntry("verified_delegation_depth", 2)
                .containsEntry("verified_delegation_subject", "refund-worker");
    }

    private static Map<String, String> grantMap(String target, String skill) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("target", target);
        m.put("skill", skill);
        return m;
    }
}
