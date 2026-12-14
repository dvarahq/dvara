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
import com.dvarahq.a2a.core.delegation.block.DelegationClaims;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.block.DelegationFormatException;
import com.dvarahq.a2a.core.delegation.verify.DelegationRefusedException.Reason;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.MapResolver;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.EXP;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NBF;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.WORKSPACE;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.grant;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.header;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.policy;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.rawBlock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A {@code ver: 2} block names the workspace it was issued for, and the verifier refuses it in any other
 * ({@code wrong-workspace}). {@code ver: 1} chains are still accepted, a chain has one {@code ver}, and the refusal is
 * audited with no token bytes in the event, the error or the log.
 *
 * <p>The threat: two workspaces that pin the same issuer keys under the same agent ids. The resolver here hands out the
 * keys in {@link TestDelegations#WORKSPACE} only, so a chain issued for {@code ws-other} and presented there stands for
 * a chain captured in one workspace and replayed in the other.
 */
class ChainWorkspaceBindingTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OTHER = "ws-other";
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
        check = new A2aVerifiedDelegationCheck(keys(), agents, new A2aDelegationProperties());
        check.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        check.setListener(new A2aVerifiedDelegationAudit(written::add));
    }

    private static MapResolver keys() {
        return new MapResolver().pin(ORCHESTRATOR).pin(BILLING);
    }

    // --- Chains ------------------------------------------------------------------------------------------------------

    private static DelegationClaims v2(String workspace, String iss, String sub, List<String> aud, String target,
                                       String skill, String pdig, String jti) {
        return new DelegationClaims(DelegationClaims.VERSION_2, iss, sub, aud, List.of(grant(target, skill)), NBF, EXP,
                pdig, jti, workspace);
    }

    private static DelegationBlock root2(String workspace) {
        return block(ORCHESTRATOR, v2(workspace, "orchestrator", "billing-agent", List.of("payments-eu", "payments-us"),
                "payments-*", "*", null, "blk-1"));
    }

    private static DelegationBlock leaf2(DelegationBlock root, String workspace) {
        return block(BILLING, v2(workspace, "billing-agent", "refund-worker", List.of("payments-eu"), "payments-eu",
                "refund", DelegationCodec.parentDigest(root), "blk-2"));
    }

    private static DelegationBlock root1() {
        return block(ORCHESTRATOR, claims("orchestrator", "billing-agent", List.of("payments-eu", "payments-us"),
                List.of(grant("payments-*", "*")), null, "blk-1"));
    }

    private static DelegationBlock leaf1(DelegationBlock root) {
        return block(BILLING, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(root), "blk-2"));
    }

    private static List<String> compacts(DelegationBlock... blocks) {
        return java.util.Arrays.stream(blocks).map(DelegationBlock::compactString).toList();
    }

    private static VerifiedDelegation verify(List<String> compacts) {
        return ChainVerifier.verify(compacts, keys(), NOW, policy());
    }

    private static void refused(ThrowingCallable call, Reason reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(DelegationRefusedException.class,
                e -> assertThat(e.reason()).as(e.getMessage()).isEqualTo(reason));
    }

    /** The v1 claims of a root block, as raw text, with {@code ver} and an optional {@code workspace} member. */
    private static String rawRootClaims(String verAndWorkspace) {
        return "{" + verAndWorkspace + ",\"iss\":\"orchestrator\",\"sub\":\"billing-agent\",\"aud\":[\"payments-eu\"],"
                + "\"authorization_details\":[{\"type\":\"dvara-a2a-skill\",\"target\":\"payments-*\",\"skill\":\"*\"}],"
                + "\"nbf\":" + NBF.getEpochSecond() + ",\"exp\":" + EXP.getEpochSecond() + ",\"jti\":\"blk-1\"}";
    }

    // --- The format --------------------------------------------------------------------------------------------------

    @Test
    void aVer2BlockWritesItsWorkspaceAfterVer_andParsesBack() {
        DelegationBlock root = root2(WORKSPACE);
        String claims = new String(DelegationCodec.claimsBytes(root.claims()), StandardCharsets.UTF_8);

        assertThat(claims).startsWith("{\"ver\":2,\"workspace\":\"ws-acme\",\"iss\":\"orchestrator\",");
        DelegationBlock parsed = DelegationCodec.parse(root.compactString());
        assertThat(parsed.version()).isEqualTo(2);
        assertThat(parsed.workspace()).isEqualTo(WORKSPACE);
        assertThat(DelegationCodec.parse(root1().compactString()).workspace()).as("a ver 1 block names none").isNull();
    }

    @Test
    void theClaimsRecordHoldsTheRule_aWorkspaceExactlyOnVer2() {
        assertThatThrownBy(() -> new DelegationClaims(2, "a", "b", List.of("c"), List.of(grant("*", "*")), NBF, EXP,
                null, "j", null)).isInstanceOf(DelegationFormatException.class).hasMessageContaining("workspace");
        assertThatThrownBy(() -> new DelegationClaims(2, "a", "b", List.of("c"), List.of(grant("*", "*")), NBF, EXP,
                null, "j", "")).isInstanceOf(DelegationFormatException.class);
        assertThatThrownBy(() -> new DelegationClaims(1, "a", "b", List.of("c"), List.of(grant("*", "*")), NBF, EXP,
                null, "j", WORKSPACE)).isInstanceOf(DelegationFormatException.class).hasMessageContaining("ver 2");
        assertThatThrownBy(() -> new DelegationClaims(3, "a", "b", List.of("c"), List.of(grant("*", "*")), NBF, EXP,
                null, "j", WORKSPACE)).isInstanceOf(DelegationFormatException.class);
    }

    /** Signed blocks the verifier must refuse as malformed: the signature verifies, the claims are not a known shape. */
    @ParameterizedTest
    @ValueSource(strings = {
            "\"ver\":2",                                    // ver 2 with no workspace
            "\"ver\":2,\"workspace\":\"\"",                 // an empty workspace
            "\"ver\":2,\"workspace\":7",                    // not a string
            "\"ver\":2,\"workspace\":[\"ws-acme\"]",        // not a string
            "\"ver\":1,\"workspace\":\"ws-acme\"",          // workspace on ver 1
            "\"ver\":3,\"workspace\":\"ws-acme\"",          // an unknown version
            "\"ver\":0",                                    // an unknown version
            "\"ver\":2,\"workspace\":\"ws-acme\",\"workspace\":\"ws-other\""})   // the claim twice
    void aSignedBlockOfNoKnownShapeIsMalformed(String verAndWorkspace) {
        String compact = rawBlock(header(ORCHESTRATOR.kid()), rawRootClaims(verAndWorkspace),
                ORCHESTRATOR.privateKey());

        refused(() -> verify(List.of(compact)), Reason.MALFORMED);
    }

    // --- The verifier ------------------------------------------------------------------------------------------------

    @Test
    void aVer2ChainVerifiesInItsWorkspace_asVersion2() {
        DelegationBlock root = root2(WORKSPACE);
        VerifiedDelegation v = verify(compacts(root, leaf2(root, WORKSPACE)));

        assertThat(v.version()).isEqualTo(2);
        assertThat(v.leafSubject()).isEqualTo("refund-worker");
        assertThat(v.chain().leaf().workspace()).isEqualTo(WORKSPACE);
    }

    @Test
    void aVer2ChainIssuedForAnotherWorkspaceIsRefused_wrongWorkspace() {
        DelegationBlock root = root2(OTHER);

        refused(() -> verify(compacts(root, leaf2(root, OTHER))), Reason.WRONG_WORKSPACE);
        refused(() -> verify(compacts(root)), Reason.WRONG_WORKSPACE);
    }

    @Test
    void oneBlockForAnotherWorkspaceIsEnough_rootOrLeaf() {
        DelegationBlock goodRoot = root2(WORKSPACE);
        refused(() -> verify(compacts(goodRoot, leaf2(goodRoot, OTHER))), Reason.WRONG_WORKSPACE);

        DelegationBlock otherRoot = root2(OTHER);
        refused(() -> verify(compacts(otherRoot, leaf2(otherRoot, WORKSPACE))), Reason.WRONG_WORKSPACE);
    }

    @Test
    void theWorkspaceIsComparedExactly() {
        for (String near : List.of("WS-ACME", "ws-acme ", " ws-acme", "ws-acme/")) {
            DelegationBlock root = root2(near);
            refused(() -> verify(compacts(root)), Reason.WRONG_WORKSPACE);
        }
    }

    @Test
    void aVer1ChainIsStillAccepted_andNamesNoWorkspace() {
        DelegationBlock root = root1();
        VerifiedDelegation v = verify(compacts(root, leaf1(root)));

        assertThat(v.version()).isEqualTo(1);
        assertThat(v.chain().root().workspace()).isNull();
    }

    @Test
    void aChainHasOneVer_mixingRefusedAsMalformed() {
        DelegationBlock v1Root = root1();
        DelegationBlock v2Leaf = block(BILLING, v2(WORKSPACE, "billing-agent", "refund-worker", List.of("payments-eu"),
                "payments-eu", "refund", DelegationCodec.parentDigest(v1Root), "blk-2"));
        refused(() -> verify(compacts(v1Root, v2Leaf)), Reason.MALFORMED);

        DelegationBlock v2Root = root2(WORKSPACE);
        refused(() -> verify(compacts(v2Root, leaf1(v2Root))), Reason.MALFORMED);
    }

    @Test
    void theRefusalMessageNamesNeitherWorkspace() {
        DelegationBlock root = root2("ws-secret-name");

        assertThatThrownBy(() -> verify(compacts(root)))
                .isInstanceOf(DelegationRefusedException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("ws-secret-name").doesNotContain(WORKSPACE));
    }

    // --- The hop: the error, the audit record and the log ------------------------------------------------------------

    private static A2aRequest hop(String header) {
        return A2aRequest.builder().workspaceId(WORKSPACE).apiKeyId("key-1").principal("billing-app")
                .targetAgentId("payments-eu").operation("message/send").skill("refund")
                .skillResolution(A2aSkillResolution.RESOLVED).sessionId("sess-1").traceId("trace-1")
                .delegationChainHeader(header).build();
    }

    /** The header, the base64url array, every block and every signature: none may leave the gateway but to the peer. */
    private static List<String> tokenBytes(String header) {
        List<String> secrets = new ArrayList<>();
        secrets.add(header.substring(A2aVerifiedDelegationCheck.SCHEME_PREFIX.length()));
        for (String compact : DelegationCodec.decodeHeaderValue(header, 8, 16384)) {
            secrets.add(compact);
            secrets.add(compact.substring(0, compact.indexOf('.')));
            secrets.add(compact.substring(compact.indexOf('.') + 1, compact.lastIndexOf('.')));
            secrets.add(compact.substring(compact.lastIndexOf('.') + 1));
        }
        return secrets;
    }

    @Test
    void aHopWithAChainForAnotherWorkspace_is403Invalid_audited_andLeaksNoTokenBytes() throws Exception {
        DelegationBlock root = root2(OTHER);
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf2(root, OTHER)));
        A2aRequest request = hop(header);

        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(A2aVerifiedDelegationCheck.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        Optional<A2aResponse> refused;
        try {
            refused = check.admit(request);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(refused).isPresent();
        A2aResponse response = refused.get();
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_DELEGATION_INVALID");
        assertThat(response.getErrorDetail()).containsExactlyEntriesOf(Map.of("reason", "wrong-workspace"));
        assertThat(response.getErrorMessage()).contains("(wrong-workspace)").contains("another workspace");
        assertThat(request.getVerifiedDelegation()).as("nothing partial is stamped").isNull();
        assertThat(A2aVerifiedDelegationCheck.outbound(request)).as("not forwarded").isNull();

        assertThat(written).extracting(AuditEvent::eventType).containsExactly("A2A_DELEGATION_INVALID");
        AuditEvent event = written.get(0);
        assertThat(event.workspaceId()).isEqualTo(WORKSPACE);
        assertThat(event.payload()).containsEntry("reason", "wrong-workspace")
                .containsEntry("target_agent_id", "payments-eu")
                .doesNotContainKeys("chain_digest", "leaf_subject", "root_issuer");
        assertThat(String.valueOf(event.payload().get("header_fingerprint"))).matches("sha256:[0-9a-f]{12}");

        String audit = JSON.writeValueAsString(written.stream().map(AuditEvent::payload).toList());
        String error = response.getErrorMessage() + " " + response.getErrorDetail();
        String logs = String.join("\n", appender.list.stream().map(e -> e.getFormattedMessage()).toList());
        assertThat(logs).contains("reason=wrong-workspace");
        for (String secret : tokenBytes(header)) {
            assertThat(audit).as("no token bytes in the audit event").doesNotContain(secret);
            assertThat(error).as("no token bytes in the error").doesNotContain(secret);
            assertThat(logs).as("no token bytes in the log").doesNotContain(secret);
        }
    }

    @Test
    void aHopWithAVer2ChainForItsWorkspace_isAdmitted_andAuditedAsVersion2() throws Exception {
        DelegationBlock root = root2(WORKSPACE);
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf2(root, WORKSPACE)));
        A2aRequest request = hop(header);

        assertThat(check.admit(request)).isEmpty();

        assertThat(request.getVerifiedDelegation()).isNotNull();
        assertThat(A2aVerifiedDelegationCheck.outbound(request)).as("forwarded unchanged").isEqualTo(header);
        AuditEvent verified = written.stream().filter(e -> "A2A_DELEGATION_VERIFIED".equals(e.eventType()))
                .findFirst().orElseThrow();
        assertThat(verified.payload()).containsEntry("chain_version", 2).containsEntry("depth", 2);
        String audit = JSON.writeValueAsString(written.stream().map(AuditEvent::payload).toList());
        for (String secret : tokenBytes(header)) {
            assertThat(audit).doesNotContain(secret);
        }
    }

    @Test
    void aHopWithAVer1Chain_isAdmittedAsBefore_andAuditedAsVersion1() {
        DelegationBlock root = root1();
        A2aRequest request = hop(DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf1(root))));

        assertThat(check.admit(request)).isEmpty();

        assertThat(written.get(0).payload()).containsEntry("chain_version", 1);
    }

    // --- a workspace that accepts only chains bound to it ------------------------------------------------------

    private void requireWorkspaceBound(boolean on) {
        check.setWorkspaceSettings(id -> WORKSPACE.equals(id)
                ? new com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings(0, false, on)
                : com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings.NONE);
    }

    @Test
    void requireWorkspaceBound_refusesAVer1Chain_403VersionNotAllowed_auditedWithTheVerifiedChain() throws Exception {
        requireWorkspaceBound(true);
        DelegationBlock root = root1();
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf1(root)));
        A2aRequest request = hop(header);

        Optional<A2aResponse> refused = check.admit(request);

        assertThat(refused).isPresent();
        A2aResponse response = refused.get();
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_DELEGATION_INVALID");
        assertThat(response.getErrorDetail()).containsExactlyEntriesOf(Map.of("reason", "version-not-allowed"));
        assertThat(response.getErrorMessage()).contains("(version-not-allowed)").contains("ver 2");
        assertThat(request.getVerifiedDelegation()).as("nothing partial is stamped").isNull();
        assertThat(A2aVerifiedDelegationCheck.outbound(request)).as("nothing is sent to the peer").isNull();

        assertThat(written).extracting(AuditEvent::eventType).containsExactly("A2A_DELEGATION_INVALID");
        assertThat(written.get(0).payload()).containsEntry("reason", "version-not-allowed")
                .containsEntry("chain_version", 1).containsKey("chain_digest");
        String audit = JSON.writeValueAsString(written.stream().map(AuditEvent::payload).toList());
        for (String secret : tokenBytes(header)) {
            assertThat(audit).as("no token bytes in the audit event").doesNotContain(secret);
            assertThat(response.getErrorMessage()).doesNotContain(secret);
        }
    }

    @Test
    void requireWorkspaceBound_admitsAVer2ChainForTheWorkspace_andAHopWithNoChain() {
        requireWorkspaceBound(true);
        DelegationBlock root = root2(WORKSPACE);

        assertThat(check.admit(hop(DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf2(root,
                WORKSPACE)))))).isEmpty();
        assertThat(check.admit(hop(null))).as("no chain is not affected").isEmpty();
        A2aRequest bearer = hop(null);
        bearer.setDelegatedToken("opaque-obo-token");
        assertThat(check.admit(bearer)).as("a bearer token is require-verified's business").isEmpty();
        assertThat(written).extracting(AuditEvent::eventType).doesNotContain("A2A_DELEGATION_INVALID");
    }

    @Test
    void requireWorkspaceBound_aVer2ChainForAnotherWorkspaceIsStillWrongWorkspace() {
        requireWorkspaceBound(true);
        DelegationBlock root = root2(OTHER);

        assertThat(check.admit(hop(DelegationCodec.encodeHeaderValue(DelegationChain.of(root)))).orElseThrow()
                .getErrorDetail()).containsEntry("reason", "wrong-workspace");
    }

    @Test
    void requireWorkspaceBoundOff_orInAnotherWorkspace_aVer1ChainIsAdmittedAsBefore() {
        DelegationBlock root = root1();
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf1(root)));

        requireWorkspaceBound(false);
        assertThat(check.admit(hop(header))).isEmpty();
        check.setWorkspaceSettings(id -> new com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings(0, false,
                OTHER.equals(id)));
        assertThat(check.admit(hop(header))).as("the setting is per workspace").isEmpty();
    }
}
