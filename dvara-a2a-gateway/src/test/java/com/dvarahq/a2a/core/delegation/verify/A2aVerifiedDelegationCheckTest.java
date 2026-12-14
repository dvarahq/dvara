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

import com.dvarahq.a2a.core.delegation.A2aCallerAgents;
import com.dvarahq.a2a.core.delegation.A2aDelegationProperties;
import com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck;
import com.dvarahq.a2a.core.delegation.block.DelegationBlock;
import com.dvarahq.a2a.core.delegation.block.DelegationChain;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.MapResolver;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.WORKSPACE;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.grant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The hop check behind the filter at 430: a verifiable chain admits a hop only inside its grants, every
 * refusal has its reason and the generic code, a bound key's chain must name the key's agent, and a hop with no chain
 * is unchanged. The design § 12 chain, signed with fresh keys: orchestrator → billing-agent → refund-worker, the leaf
 * granting {@code refund} on {@code payments-eu} only.
 */
class A2aVerifiedDelegationCheckTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Agent ORCHESTRATOR = Agent.generate("orchestrator");
    private static final Agent BILLING = Agent.generate("billing-agent");

    private final InMemoryAgents agents = new InMemoryAgents();
    private final List<String> refusals = new ArrayList<>();
    private final List<String> verified = new ArrayList<>();
    private A2aDelegationProperties properties;
    private A2aVerifiedDelegationCheck check;

    @BeforeEach
    void setUp() {
        agents.add("payments-eu", null);
        agents.add("payments-us", null);
        agents.add("refund-worker", "spiffe://acme.example/ns/pay/sa/refund");
        agents.add("planner", null);
        properties = new A2aDelegationProperties();
        check = check(new MapResolver().pin(ORCHESTRATOR).pin(BILLING));
    }

    private A2aVerifiedDelegationCheck check(DelegationKeyResolver resolver) {
        A2aVerifiedDelegationCheck c = new A2aVerifiedDelegationCheck(resolver, agents, properties);
        c.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        c.setListener(new A2aVerifiedDelegationCheck.Listener() {
            @Override
            public void verified(A2aRequest request, VerifiedDelegation v) {
                verified.add(v.chainDigest());
            }

            @Override
            public void refused(A2aRequest request, A2aVerifiedDelegationCheck.Refusal refusal) {
                refusals.add(refusal.reason());
            }
        });
        return c;
    }

    // --- Chains ------------------------------------------------------------------------------------------------------

    private static DelegationBlock root() {
        return block(ORCHESTRATOR, claims("orchestrator", "billing-agent", List.of("payments-eu", "payments-us"),
                List.of(grant("payments-*", "*")), null, "blk-1"));
    }

    private static DelegationBlock leaf(DelegationBlock parent, String sub, List<String> aud, String target,
                                        String skill) {
        return block(BILLING, claims("billing-agent", sub, aud, List.of(grant(target, skill)),
                DelegationCodec.parentDigest(parent), "blk-2"));
    }

    /** The design § 12 chain: refund-worker may call refund on payments-eu. */
    private static String exampleHeader() {
        DelegationBlock root = root();
        return DelegationCodec.encodeHeaderValue(DelegationChain.of(root,
                leaf(root, "refund-worker", List.of("payments-eu"), "payments-eu", "refund")));
    }

    private static String header(String... compacts) throws Exception {
        return A2aVerifiedDelegationCheck.SCHEME_PREFIX + TestDelegations.B64.encodeToString(
                JSON.writeValueAsString(List.of(compacts)).getBytes(StandardCharsets.UTF_8));
    }

    private static A2aRequest hop(String header, String target, A2aSkillResolution resolution, String skill) {
        return A2aRequest.builder().workspaceId(WORKSPACE).apiKeyId("key-1").targetAgentId(target)
                .operation(resolution == A2aSkillResolution.NOT_APPLICABLE ? "tasks/get" : "message/send")
                .skill(skill).skillResolution(resolution).delegationChainHeader(header).build();
    }

    private static A2aRequest refundHop(String header) {
        return hop(header, "payments-eu", A2aSkillResolution.RESOLVED, "refund");
    }

    /**
     * The code each reason is answered with, written out here rather than read from {@code codeFor}
     * (design § 6, § 10): a widen and a window each have their own code, every other reason is the generic one.
     */
    private static String expectedCode(String reason) {
        return switch (reason) {
            case "scope-widened" -> "A2A_DELEGATION_SCOPE_WIDENED";
            case "expired" -> "A2A_DELEGATION_EXPIRED";
            default -> "A2A_DELEGATION_INVALID";
        };
    }

    private void assertRefused(A2aRequest request, String reason) {
        Optional<A2aResponse> refused = check.admit(request);
        assertThat(refused).as("refused " + reason).isPresent();
        assertThat(refused.get().getHttpStatus()).isEqualTo(403);
        assertThat(refused.get().getErrorCode()).as("the code of " + reason).isEqualTo(expectedCode(reason));
        assertThat(refused.get().getErrorDetail()).as("the reason, for the error's data")
                .containsExactlyEntriesOf(java.util.Map.of("reason", reason));
        assertThat(refused.get().getErrorMessage()).contains("(" + reason + ")");
        assertThat(refusals).containsExactly(reason);
        assertThat(request.getVerifiedDelegation()).as("nothing partial is stamped").isNull();
        assertThat(A2aVerifiedDelegationCheck.outbound(request)).as("a refused chain is not forwarded").isNull();
    }

    // --- Admitted ----------------------------------------------------------------------------------------------------

    @Test
    void aValidChainAdmitsTheHopItGrants_andStampsTheLeafGrants() {
        String header = exampleHeader();
        A2aRequest request = refundHop(header);

        assertThat(check.admit(request)).isEmpty();

        A2aVerifiedDelegation stamped = request.getVerifiedDelegation();
        assertThat(stamped).isNotNull();
        assertThat(stamped.leafSubject()).isEqualTo("refund-worker");
        assertThat(stamped.grants()).containsExactly(
                new A2aVerifiedDelegation.Grant("dvara-a2a-skill", "payments-eu", "refund"));
        assertThat(stamped.audience()).containsExactly("payments-eu");
        assertThat(stamped.depth()).isEqualTo(2);
        assertThat(stamped.path()).hasSize(2);
        assertThat(stamped.chainDigest()).isNotBlank();
        assertThat(stamped.rootIssuer()).as("the hop row keeps whose authority it was").isEqualTo("orchestrator");
        assertThat(verified).containsExactly(stamped.chainDigest());
        // Forwarded to the peer unchanged: the gateway appends no block.
        assertThat(A2aVerifiedDelegationCheck.outbound(request)).isEqualTo(header);
    }

    @Test
    void noChain_theHopIsUnchanged() {
        A2aRequest request = hop(null, "payments-eu", A2aSkillResolution.RESOLVED, "anything");

        assertThat(check.admit(request)).isEmpty();
        assertThat(request.getVerifiedDelegation()).isNull();
        assertThat(A2aVerifiedDelegationCheck.outbound(request)).isNull();
        assertThat(refusals).isEmpty();
        assertThat(verified).isEmpty();
    }

    @Test
    void aTaskOperationIsAdmittedByTarget_whateverTheGrantedSkill() {
        A2aRequest request = hop(exampleHeader(), "payments-eu", A2aSkillResolution.NOT_APPLICABLE, null);

        assertThat(check.admit(request)).isEmpty();
        assertThat(request.getVerifiedDelegation()).isNotNull();
    }

    @Test
    void aStaleStampIsClearedWhenTheHopBringsNoChain() {
        A2aRequest request = refundHop(exampleHeader());
        check.admit(request);
        request.setDelegationChainHeader(null);

        assertThat(check.admit(request)).isEmpty();
        assertThat(request.getVerifiedDelegation()).isNull();
    }

    // --- Admission by the grants (design § 4) -----------------------------------------------------------------------

    @Test
    void aSkillOutsideTheGrantIsRefused() {
        assertRefused(hop(exampleHeader(), "payments-eu", A2aSkillResolution.RESOLVED, "void"), "not-granted");
    }

    @Test
    void aHopThatNamesNoSkillIsRefused_whenTheGrantNamesOne() {
        assertRefused(hop(exampleHeader(), "payments-eu", A2aSkillResolution.ABSENT, null), "not-granted");
    }

    @Test
    void anAmbiguousSkillIsRefused() {
        assertRefused(hop(exampleHeader(), "payments-eu", A2aSkillResolution.AMBIGUOUS, null), "not-granted");
    }

    @Test
    void aHopThatNamesNoSkillIsAdmitted_byAGrantOfEverySkill() {
        DelegationBlock root = root();
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root,
                leaf(root, "refund-worker", List.of("payments-eu"), "payments-eu", "*")));

        assertThat(check.admit(hop(header, "payments-eu", A2aSkillResolution.ABSENT, null))).isEmpty();
    }

    // --- Refused by the verifier, one reason each --------------------------------------------------------------------

    @Test
    void aTargetNotInTheLeafAudienceIsRefused() {
        assertRefused(hop(exampleHeader(), "payments-us", A2aSkillResolution.RESOLVED, "refund"), "wrong-audience");
    }

    @Test
    void theTargetsWorkloadIdentityInAudIsEnough() {
        agents.add("payments-eu", "spiffe://acme.example/ns/pay/sa/payments-eu");
        DelegationBlock root = block(ORCHESTRATOR, claims("orchestrator", "billing-agent",
                List.of("spiffe://acme.example/ns/pay/sa/payments-eu"), List.of(grant("payments-*", "*")), null, "b1"));
        DelegationBlock leaf = leaf(root, "refund-worker", List.of("spiffe://acme.example/ns/pay/sa/payments-eu"),
                "payments-eu", "refund");

        assertThat(check.admit(refundHop(DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf)))))
                .isEmpty();
    }

    @Test
    void aWidenedGrantIsRefused() {
        DelegationBlock root = root();
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root,
                leaf(root, "refund-worker", List.of("payments-eu"), "identity-*", "refund")));

        assertRefused(hop(header, "payments-eu", A2aSkillResolution.RESOLVED, "refund"), "scope-widened");
    }

    @Test
    void aWidenedAudienceIsRefused() {
        DelegationBlock root = root();
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root,
                leaf(root, "refund-worker", List.of("payments-eu", "payments-apac"), "payments-eu", "refund")));

        assertRefused(refundHop(header), "scope-widened");
    }

    @Test
    void aChangedSignatureIsRefused() throws Exception {
        DelegationBlock root = root();
        String leaf = leaf(root, "refund-worker", List.of("payments-eu"), "payments-eu", "refund").compactString();
        char last = leaf.charAt(leaf.length() - 2);
        String tampered = leaf.substring(0, leaf.length() - 2) + (last == 'A' ? 'B' : 'A') + leaf.charAt(leaf.length() - 1);

        assertRefused(refundHop(header(root.compactString(), tampered)), "bad-sig");
    }

    @Test
    void aBlockSignedByAnUnknownKeyIsRefused() {
        check = check(new MapResolver().pin(ORCHESTRATOR));   // billing-agent's key is not pinned

        assertRefused(refundHop(exampleHeader()), "unresolved-key");
    }

    @Test
    void aBlockNotLinkedToItsParentIsRefused() {
        DelegationBlock root = root();
        DelegationBlock other = block(ORCHESTRATOR, claims("orchestrator", "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-*", "*")), null, "blk-other"));
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root,
                leaf(other, "refund-worker", List.of("payments-eu"), "payments-eu", "refund")));

        assertRefused(refundHop(header), "broken-chain");
    }

    @Test
    void anExpiredChainIsRefused() {
        check.setClock(Clock.fixed(TestDelegations.EXP.plusSeconds(1), ZoneOffset.UTC));

        assertRefused(refundHop(exampleHeader()), "expired");
    }

    @Test
    void aBlockLivingLongerThanTheCeilingIsRefused() {
        properties.setMaxTokenLifetimeSeconds(60);   // the example blocks live 900 s

        assertRefused(refundHop(exampleHeader()), "expired");
    }

    /**
     * The fleet's ceiling is bounded like a workspace's (1 to 86400, design § 16.4): a gateway does not start
     * with a ceiling that would let a long-lived chain through.
     */
    @Test
    void theFleetCeilingIsOneSecondToOneDay_likeAWorkspaces() {
        A2aDelegationProperties fleet = new A2aDelegationProperties();
        fleet.setMaxTokenLifetimeSeconds(A2aVerifiedDelegationSettings.MAX_TOKEN_LIFETIME_LIMIT);
        assertThat(fleet.getMaxTokenLifetimeSeconds()).isEqualTo(86_400);

        for (long outside : new long[]{0, -1, 86_401, 31_536_000}) {
            assertThatThrownBy(() -> fleet.setMaxTokenLifetimeSeconds(outside)).as("%d", outside)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("a2a.delegation.max-token-lifetime-seconds must be 1 to 86400");
        }
        assertThat(fleet.getMaxTokenLifetimeSeconds()).isEqualTo(86_400);
    }

    @Test
    void aHeaderThatIsNotAChainIsRefused() {
        assertRefused(refundHop(A2aVerifiedDelegationCheck.SCHEME_PREFIX + "not base64 at all!"), "malformed");
    }

    @Test
    void aChainLongerThanTheBoundIsRefused() {
        properties.setMaxChainDepth(1);

        assertRefused(refundHop(exampleHeader()), "malformed");
    }

    @Test
    void aHeaderOverTheByteBoundIsRefused() {
        properties.setMaxHeaderBytes(64);

        assertRefused(refundHop(exampleHeader()), "malformed");
    }

    @Test
    void aBlockWithCnfIsRefused() throws Exception {
        String claimsJson = "{\"ver\":1,\"iss\":\"orchestrator\",\"sub\":\"refund-worker\",\"aud\":[\"payments-eu\"],"
                + "\"authorization_details\":[{\"type\":\"dvara-a2a-skill\",\"target\":\"payments-eu\",\"skill\":\"refund\"}],"
                + "\"nbf\":" + TestDelegations.NBF.getEpochSecond() + ",\"exp\":" + TestDelegations.EXP.getEpochSecond()
                + ",\"jti\":\"blk-cnf\",\"cnf\":{\"jkt\":\"x\"}}";
        String root = TestDelegations.rawBlock(TestDelegations.header(ORCHESTRATOR.kid()), claimsJson,
                ORCHESTRATOR.privateKey());

        assertRefused(refundHop(header(root)), "unsupported");
    }

    // --- The holder: a bound key's chain must name the key's agent ---------------------------------------------------

    @Test
    void aKeyBoundToTheLeafSubjectIsAdmitted() {
        A2aRequest request = refundHop(exampleHeader());
        request.setBoundAgentId("refund-worker");

        assertThat(check.admit(request)).isEmpty();
    }

    @Test
    void aKeyBoundToAnotherAgentIsRefused() {
        A2aRequest request = refundHop(exampleHeader());
        request.setBoundAgentId("planner");

        assertRefused(request, "agent-binding");
    }

    @Test
    void theBoundAgentIsNamedByItsWorkloadIdentity() {
        DelegationBlock root = root();
        String header = DelegationCodec.encodeHeaderValue(DelegationChain.of(root,
                leaf(root, "spiffe://acme.example/ns/pay/sa/refund", List.of("payments-eu"), "payments-eu", "refund")));
        A2aRequest request = refundHop(header);
        request.setBoundAgentId("refund-worker");

        assertThat(check.admit(request)).isEmpty();
    }

    @Test
    void theBindingIsLookedUpWhenNoEarlierCheckDidIt() {
        check.setCallerAgents(new A2aCallerAgents(bindings(new A2aApiKeyBinding("key-1", WORKSPACE, "planner")),
                agents));

        assertRefused(refundHop(exampleHeader()), "agent-binding");
    }

    @Test
    void anUnreadableBindingRefusesTheChain_with503() {
        check.setCallerAgents(new A2aCallerAgents(failingBindings(), agents));
        A2aRequest request = refundHop(exampleHeader());

        Optional<A2aResponse> refused = check.admit(request);

        assertThat(refused).isPresent();
        assertThat(refused.get().getHttpStatus()).isEqualTo(503);
        assertThat(refused.get().getErrorCode()).isEqualTo("A2A_DELEGATION_BINDING_UNAVAILABLE");
        assertThat(refused.get().getErrorDetail()).containsExactlyEntriesOf(
                java.util.Map.of("reason", "binding-unavailable"));
        assertThat(refusals).containsExactly("binding-unavailable");
        assertThat(request.getVerifiedDelegation()).isNull();
    }

    @Test
    void anUnboundKeysChainNarrowsTheHop_andNamesNobody() {
        A2aRequest request = refundHop(exampleHeader());

        assertThat(check.admit(request)).isEmpty();
        assertThat(request.getSourceAgentId()).as("the chain never sets the caller").isNull();
    }

    // ---: the workspace's lifetime ceiling and require-verified (design § 9) -----------------------------

    private void workspace(long lifetimeSeconds, boolean requireVerified) {
        check.setWorkspaceSettings(id -> WORKSPACE.equals(id)
                ? new A2aVerifiedDelegationSettings(lifetimeSeconds, requireVerified)
                : A2aVerifiedDelegationSettings.NONE);
    }

    private static A2aRequest bearerHop(String token) {
        A2aRequest request = refundHop(null);
        request.setDelegatedToken(token);
        return request;
    }

    @Test
    void aWorkspaceCeilingBelowTheFleetsRefusesALongerBlock() {
        workspace(600, false);   // the example blocks live 900 s; the fleet allows 900

        assertRefused(refundHop(exampleHeader()), "expired");
    }

    @Test
    void aWorkspaceCeilingAboveTheFleetsDoesNotRaiseIt() {
        properties.setMaxTokenLifetimeSeconds(60);
        workspace(3600, false);

        assertRefused(refundHop(exampleHeader()), "expired");
    }

    @Test
    void aWorkspaceCeilingTheBlocksFitIsAdmitted() {
        workspace(900, false);

        assertThat(check.admit(refundHop(exampleHeader()))).isEmpty();
    }

    @Test
    void requireVerified_refusesABearerToken_asUnverified() {
        workspace(0, true);

        assertRefused(bearerHop("opaque-obo-token"), "unverified");
    }

    @Test
    void requireVerifiedOff_forwardsABearerTokenAsBefore() {
        workspace(0, false);
        A2aRequest request = bearerHop("opaque-obo-token");

        assertThat(check.admit(request)).isEmpty();
        assertThat(refusals).isEmpty();
        assertThat(request.getDelegatedToken()).isEqualTo("opaque-obo-token");
    }

    @Test
    void requireVerified_admitsAVerifiedChain_andAHopWithNoHeader() {
        workspace(0, true);

        assertThat(check.admit(refundHop(exampleHeader()))).isEmpty();
        assertThat(check.admit(refundHop(null))).as("no header is not a token").isEmpty();
        assertThat(check.admit(bearerHop("  "))).as("a blank value is no token").isEmpty();
        assertThat(refusals).isEmpty();
    }

    @Test
    void requireVerified_isPerWorkspace() {
        check.setWorkspaceSettings(id -> new A2aVerifiedDelegationSettings(0, "other".equals(id)));

        assertThat(check.admit(bearerHop("opaque-obo-token"))).isEmpty();
    }

    @Test
    void aFailedSettingsReadUsesTheSettingsLastReadOnThisPod() {
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean();
        check.setWorkspaceSettings(id -> {
            if (fail.get()) {
                throw new IllegalStateException("bundle unreadable");
            }
            return new A2aVerifiedDelegationSettings(0, true);
        });
        assertRefused(bearerHop("opaque-obo-token"), "unverified");
        refusals.clear();
        fail.set(true);

        assertRefused(bearerHop("opaque-obo-token"), "unverified");
    }

    /** Every reason the verifier and the hop can give has a code and a status; none falls through. */
    @Test
    void everyReasonHasItsCodeAndStatus() {
        for (DelegationRefusedException.Reason reason : DelegationRefusedException.Reason.values()) {
            assertThat(A2aVerifiedDelegationCheck.codeFor(reason.wire())).as(reason.wire())
                    .isEqualTo(expectedCode(reason.wire()));
            assertThat(A2aVerifiedDelegationCheck.statusFor(reason.wire())).as(reason.wire()).isEqualTo(403);
        }
        for (String hop : List.of(A2aVerifiedDelegationCheck.REASON_AGENT_BINDING,
                A2aVerifiedDelegationCheck.REASON_NOT_GRANTED, A2aVerifiedDelegationCheck.REASON_UNVERIFIED,
                A2aVerifiedDelegationCheck.REASON_VERSION_NOT_ALLOWED)) {
            assertThat(A2aVerifiedDelegationCheck.codeFor(hop)).isEqualTo("A2A_DELEGATION_INVALID");
            assertThat(A2aVerifiedDelegationCheck.statusFor(hop)).isEqualTo(403);
        }
        assertThat(A2aVerifiedDelegationCheck.codeFor("binding-unavailable"))
                .isEqualTo("A2A_DELEGATION_BINDING_UNAVAILABLE");
        assertThat(A2aVerifiedDelegationCheck.statusFor("binding-unavailable")).isEqualTo(503);
    }

    @Test
    void onlyTheDvaraDelegSchemeIsAChain() {
        assertThat(A2aVerifiedDelegationCheck.isChain("DvaraDeleg abc")).isTrue();
        assertThat(A2aVerifiedDelegationCheck.isChain("Bearer abc")).isFalse();
        assertThat(A2aVerifiedDelegationCheck.isChain("opaque-obo-token")).isFalse();
        assertThat(A2aVerifiedDelegationCheck.isChain("DvaraDeleg")).isFalse();
        assertThat(A2aVerifiedDelegationCheck.isChain(null)).isFalse();
    }

    // --- Doubles -----------------------------------------------------------------------------------------------------

    private static A2aApiKeyBindingRepository bindings(A2aApiKeyBinding binding) {
        return new A2aApiKeyBindingRepository() {
            @Override public Optional<A2aApiKeyBinding> findByApiKeyId(String id) {
                return binding.apiKeyId().equals(id) ? Optional.of(binding) : Optional.empty();
            }
            @Override public List<A2aApiKeyBinding> findByWorkspaceId(String w) { return List.of(binding); }
            @Override public List<A2aApiKeyBinding> findAll() { return List.of(binding); }
            @Override public void save(A2aApiKeyBinding b) { }
            @Override public boolean deleteByApiKeyId(String id) { return false; }
        };
    }

    private static A2aApiKeyBindingRepository failingBindings() {
        return new A2aApiKeyBindingRepository() {
            @Override public Optional<A2aApiKeyBinding> findByApiKeyId(String id) {
                throw new IllegalStateException("store down");
            }
            @Override public List<A2aApiKeyBinding> findByWorkspaceId(String w) { return List.of(); }
            @Override public List<A2aApiKeyBinding> findAll() { return List.of(); }
            @Override public void save(A2aApiKeyBinding b) { }
            @Override public boolean deleteByApiKeyId(String id) { return false; }
        };
    }

    static final class InMemoryAgents implements A2aAgentRepository {
        private final List<A2aAgent> rows = new ArrayList<>();

        void add(String agentId, String workloadIdentity) {
            rows.removeIf(a -> agentId.equals(a.getAgentId()));
            rows.add(A2aAgent.builder().id(agentId + "@" + WORKSPACE).agentId(agentId).workspaceId(WORKSPACE)
                    .workloadIdentity(workloadIdentity).status(A2aAgentStatus.ACTIVE).build());
        }

        @Override public Optional<A2aAgent> findById(String id) {
            return rows.stream().filter(a -> id.equals(a.getId())).findFirst();
        }
        @Override public List<A2aAgent> findAll() { return List.copyOf(rows); }
        @Override public List<A2aAgent> findByWorkspaceId(String t) {
            return rows.stream().filter(a -> t.equals(a.getWorkspaceId())).toList();
        }
        @Override public Optional<A2aAgent> findByAgentIdAndWorkspaceId(String agentId, String t) {
            return rows.stream().filter(a -> agentId.equals(a.getAgentId()) && t.equals(a.getWorkspaceId())).findFirst();
        }
        @Override public A2aAgent save(A2aAgent agent) { rows.add(agent); return agent; }
        @Override public boolean deleteById(String id) { return rows.removeIf(a -> id.equals(a.getId())); }
    }
}
