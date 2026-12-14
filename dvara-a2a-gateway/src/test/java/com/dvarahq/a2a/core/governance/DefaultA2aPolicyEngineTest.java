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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.gateway.core.a2a.A2aPolicy;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyStatus;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DefaultA2aPolicyEngineTest {

    private final A2aPolicyRepository repo = mock(A2aPolicyRepository.class);
    private final DefaultA2aPolicyEngine engine = new DefaultA2aPolicyEngine(repo);

    private static A2aPolicy policy(String dsl) {
        return A2aPolicy.builder().id("p1").workspaceId("t1").name("pol").dsl(dsl)
                .status(A2aPolicyStatus.ACTIVE).version(1).build();
    }

    private static A2aRequest hop(String source, String target, String skill) {
        return A2aRequest.builder().workspaceId("t1").sourceAgentId(source).targetAgentId(target).skill(skill).build();
    }

    @Test
    void noPolicies_defaultAllow() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of());
        assertThat(engine.evaluate(hop("planner", "researcher", "search")).allowed()).isTrue();
    }

    @Test
    void denyRule_withGlobTarget_denies() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { target: "billing-*" }
                    effect: DENY
                    reason: "no agent may call billing agents"
                """)));
        var decision = engine.evaluate(hop("planner", "billing-svc", "charge"));
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).contains("billing");
    }

    /** A rule can name the verified user token's sub and groups; a hop without a verified user is not matched. */
    @Test
    void authSubAndGroupsMatchOnlyAVerifiedUser() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { target: "fraud-check", auth: { groups: "lending-*" } }
                    effect: ALLOW
                  - match: { target: "fraud-check", auth: { sub: "*@bank.example" } }
                    effect: WARN
                  - match: { target: "fraud-check" }
                    effect: DENY
                    reason: "only lending officers"
                """)));
        A2aRequest officer = hop("onboarding", "fraud-check", "score");
        officer.setAuthSubject("priya@bank.example");
        officer.setAuthGroups(List.of("tellers", "lending-officers"));
        assertThat(engine.evaluate(officer).allowed()).isTrue();

        A2aRequest teller = hop("onboarding", "fraud-check", "score");
        teller.setAuthSubject("meena@bank.example");
        teller.setAuthGroups(List.of("tellers"));
        assertThat(engine.evaluate(teller).allowed()).isFalse();

        assertThat(engine.evaluate(hop("onboarding", "fraud-check", "score")).allowed())
                .as("no verified user matches no auth rule").isFalse();
    }

    @Test
    void firstMatchWins_allowBeforeDeny() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { target: "researcher" }
                    effect: ALLOW
                  - match: { target: "*" }
                    effect: DENY
                """)));
        assertThat(engine.evaluate(hop("planner", "researcher", "search")).allowed()).isTrue();
    }

    @Test
    void warnRule_allowsWithWarnings() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { source: "planner" }
                    effect: WARN
                    reason: "planner activity is audited"
                """)));
        var decision = engine.evaluate(hop("planner", "researcher", "search"));
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.hasWarnings()).isTrue();
    }

    /**
     * A policy that will not parse used to be skipped, and the hop it was written to deny was
     * served. It now refuses every hop it covers, because nothing can say which hops it would have
     * matched. The valid DENY beside it does not rescue a hop it does not match.
     */
    @Test
    void aPolicyThatWillNotParseRefusesEveryHopItCovers() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(
                policy(":::not valid yaml:::["),
                policy("""
                        rules:
                          - match: { target: "secret-agent" }
                            effect: DENY
                        """)));
        DefaultA2aPolicyEngine fresh = new DefaultA2aPolicyEngine(repo);
        assertRefused(fresh, hop("a", "some-other-agent", "x"));
        assertRefused(fresh, hop("a", "secret-agent", "x"));
    }

    /** The issue's second fixture: the rule parses as YAML, but `match` is a string, not a mapping. */
    @Test
    void aRuleWhoseMatchIsNotAMappingRefusesTheHop() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: "billing"
                    effect: DENY
                """)));
        assertRefused(new DefaultA2aPolicyEngine(repo), hop("planner", "anything", "x"));
    }

    /** A policy that parses to nothing to match is not broken: it allows, as before. */
    @Test
    void aPolicyWithNothingToMatchStillAllows() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(
                policy("{}"), policy("rules: []"), policy("   ")));
        assertThat(new DefaultA2aPolicyEngine(repo).evaluate(hop("a", "b", "c")).allowed()).isTrue();
    }

    /** Fixing the policy, which the config refresher follows with a reload, lets hops through again. */
    @Test
    void fixingTheBrokenPolicyLiftsTheRefusal() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy(":::not valid yaml:::[")));
        DefaultA2aPolicyEngine fresh = new DefaultA2aPolicyEngine(repo);
        assertRefused(fresh, hop("a", "b", "c"));

        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { target: "secret-agent" }
                    effect: DENY
                """)));
        fresh.reload();
        assertThat(fresh.evaluate(hop("a", "b", "c")).allowed()).isTrue();
    }

    private static void assertRefused(DefaultA2aPolicyEngine engine, A2aRequest hop) {
        assertThatThrownBy(() -> engine.evaluate(hop))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_POLICY_ERROR"))
                .hasMessageContaining("p1");
    }

    /** A misspelled effect no longer becomes ALLOW and switches off the DENY rule after it. */
    @Test
    void aMisspelledEffectDeniesRatherThanAllowing() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { target: "payments" }
                    effect: DENNY
                  - match: { target: "payments" }
                    effect: DENY
                """)));
        assertThat(new DefaultA2aPolicyEngine(repo).evaluate(hop("planner", "payments", "x")).allowed()).isFalse();
    }

    @Test
    void sourceGlob_matchesCaller() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { source: "unt*", target: "researcher" }
                    effect: DENY
                """)));
        assertThat(engine.evaluate(hop("untrusted-bot", "researcher", "x")).allowed()).isFalse();
        assertThat(engine.evaluate(hop("trusted-bot", "researcher", "x")).allowed()).isTrue();
    }

    // ---- a hop whose skill is missing or conflicting is never "allowed with no skill" ----

    private static A2aRequest messageHop(String target, String skill, A2aSkillResolution resolution) {
        return A2aRequest.builder().workspaceId("t1").sourceAgentId("planner").targetAgentId(target)
                .operation("message/send").skill(skill).skillResolution(resolution).build();
    }

    private static final String DENY_REFUND = """
            rules:
              - match: { target: "billing", skill: "refund*" }
                effect: DENY
                reason: "no refunds via A2A"
            """;

    @Test
    void noSkillOnAMessageHop_meetsTheSkillDenyRule_denies() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy(DENY_REFUND)));
        A2aRequest hop = messageHop("billing", null, A2aSkillResolution.ABSENT);

        var decision = engine.evaluate(hop);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).contains("no refunds via A2A").contains("names no skill").contains("refund*");
        assertThat(decision.policyId()).isEqualTo("p1");
        assertThat(hop.getSkillUnresolvedControls()).containsExactly("policy:p1/rule-0");
    }

    @Test
    void noSkillAndNoResolutionSet_onAMessageHop_stillFailsClosed() {
        // A path that forgets to say how the skill was found must not reopen the gap.
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy(DENY_REFUND)));
        assertThat(engine.evaluate(messageHop("billing", null, null)).allowed()).isFalse();
    }

    @Test
    void noSkill_onAnotherTarget_isNotCaughtByTheSkillRule() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy(DENY_REFUND)));
        A2aRequest hop = messageHop("researcher", null, A2aSkillResolution.ABSENT);
        assertThat(engine.evaluate(hop).allowed()).isTrue();
        assertThat(hop.getSkillUnresolvedControls()).isEmpty();
    }

    @Test
    void noSkill_neverMeetsASkillAllowRule() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { skill: "search" }
                    effect: ALLOW
                  - match: { target: "*" }
                    effect: DENY
                    reason: "only search"
                """)));
        var decision = engine.evaluate(messageHop("researcher", null, A2aSkillResolution.ABSENT));
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).isEqualTo("only search");
    }

    @Test
    void noSkill_meetsASkillWarnRule() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { skill: "export*" }
                    effect: WARN
                    reason: "exports are watched"
                """)));
        A2aRequest hop = messageHop("researcher", null, A2aSkillResolution.ABSENT);
        var decision = engine.evaluate(hop);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.warnings()).extracting(w -> w.message()).containsExactly("exports are watched");
        assertThat(hop.getSkillUnresolvedControls()).containsExactly("policy:p1/rule-0");
    }

    @Test
    void conflictingSkills_areDenied_evenWithNoPolicy() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of());
        A2aRequest hop = messageHop("billing", null, A2aSkillResolution.AMBIGUOUS);
        var decision = engine.evaluate(hop);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).contains("more than one skill");
        assertThat(hop.getSkillUnresolvedControls()).containsExactly("policy:ambiguous");
    }

    @Test
    void aTaskOperation_invokesNoSkill_soTheSkillRuleDoesNotApply() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy(DENY_REFUND)));
        A2aRequest taskOp = A2aRequest.builder().workspaceId("t1").sourceAgentId("planner").targetAgentId("billing")
                .operation("tasks/get").skillResolution(A2aSkillResolution.NOT_APPLICABLE).build();
        assertThat(engine.evaluate(taskOp).allowed()).isTrue();
    }

    @Test
    void theNamedSkill_isStillJudgedOnItsOwn() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy(DENY_REFUND)));
        assertThat(engine.evaluate(messageHop("billing", "quote", A2aSkillResolution.RESOLVED)).allowed()).isTrue();
        assertThat(engine.evaluate(messageHop("billing", "refund_full", A2aSkillResolution.RESOLVED)).allowed())
                .isFalse();
    }

    // ---- across policies a DENY in any policy wins; inside one policy the first match decides ----

    private static A2aPolicy policy(String id, String workspaceId, String dsl) {
        return A2aPolicy.builder().id(id).workspaceId(workspaceId).name(id).dsl(dsl)
                .status(A2aPolicyStatus.ACTIVE).version(1).build();
    }

    private static final A2aPolicy PLATFORM_NO_PAYMENTS = policy("p-200", null, """
            rules:
              - match: { target: "payments-agent" }
                effect: DENY
                reason: "platform: nobody calls payments"
            """);

    /** A newer workspace policy: in the bundle (newest first) it used to be read first, and its ALLOW won. */
    private static final A2aPolicy WORKSPACE_ALLOW_ALL = policy("p-900", "t1", """
            rules:
              - match: { source: "*" }
                effect: ALLOW
            """);

    private A2aPolicyDecision decide(A2aRequest hop, List<A2aPolicy> policies) {
        when(repo.findActiveForWorkspace("t1")).thenReturn(policies);
        return new DefaultA2aPolicyEngine(repo).evaluate(hop);
    }

    @Test
    void aWorkspaceAllowPolicy_cannotCancelAPlatformDeny_inEitherOrder() {
        for (List<A2aPolicy> order : List.of(List.of(WORKSPACE_ALLOW_ALL, PLATFORM_NO_PAYMENTS),
                List.of(PLATFORM_NO_PAYMENTS, WORKSPACE_ALLOW_ALL))) {
            var decision = decide(hop("planner", "payments-agent", "pay"), order);
            assertThat(decision.allowed()).as("order %s", order.stream().map(A2aPolicy::getId).toList()).isFalse();
            assertThat(decision.policyId()).isEqualTo("p-200");
            assertThat(decision.reason()).isEqualTo("platform: nobody calls payments");
        }
        assertThat(decide(hop("planner", "researcher", "search"),
                List.of(WORKSPACE_ALLOW_ALL, PLATFORM_NO_PAYMENTS)).allowed()).isTrue();
    }

    @Test
    void anExceptionInsideOnePolicy_stillRelaxesItsOwnDeny() {
        A2aPolicy withException = policy("p-500", "t1", """
                rules:
                  - match: { source: "finance-bot", target: "payments-agent" }
                    effect: ALLOW
                  - match: { target: "payments-agent" }
                    effect: DENY
                    reason: "only finance-bot pays"
                """);
        A2aPolicy unrelated = policy("p-100", null, """
                rules:
                  - match: { target: "billing-*" }
                    effect: DENY
                """);
        assertThat(decide(hop("finance-bot", "payments-agent", "pay"), List.of(unrelated, withException)).allowed())
                .isTrue();
        var other = decide(hop("planner", "payments-agent", "pay"), List.of(withException, unrelated));
        assertThat(other.allowed()).isFalse();
        assertThat(other.reason()).isEqualTo("only finance-bot pays");
    }

    @Test
    void anExceptionInAnotherPolicy_noLongerRelaxesTheDeny() {
        A2aPolicy exception = policy("p-100", "t1", """
                rules:
                  - match: { source: "finance-bot", target: "payments-agent" }
                    effect: ALLOW
                """);
        var decision = decide(hop("finance-bot", "payments-agent", "pay"), List.of(exception, PLATFORM_NO_PAYMENTS));
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.policyId()).isEqualTo("p-200");
    }

    @Test
    void twoPoliciesThatDeny_reportTheLowestPolicyId_inEitherOrder() {
        A2aPolicy later = policy("p-300", "t1", """
                rules:
                  - match: { target: "payments-agent" }
                    effect: DENY
                    reason: "workspace: no payments"
                """);
        for (List<A2aPolicy> order : List.of(List.of(later, PLATFORM_NO_PAYMENTS),
                List.of(PLATFORM_NO_PAYMENTS, later))) {
            var decision = decide(hop("planner", "payments-agent", "pay"), order);
            assertThat(decision.policyId()).isEqualTo("p-200");
            assertThat(decision.ruleId()).isEqualTo("rule-0");
            assertThat(decision.reason()).isEqualTo("platform: nobody calls payments");
        }
    }

    @Test
    void anAllowInOnePolicy_keepsTheWarningsOfAnother_inPolicyIdOrder() {
        A2aPolicy warnB = policy("p-800", "t1", """
                rules:
                  - match: { target: "researcher" }
                    effect: WARN
                    reason: "researcher is watched"
                """);
        A2aPolicy warnA = policy("p-050", null, """
                rules:
                  - match: { source: "planner" }
                    effect: WARN
                    reason: "planner is watched"
                """);
        for (List<A2aPolicy> order : List.of(List.of(WORKSPACE_ALLOW_ALL, warnB, warnA),
                List.of(warnA, warnB, WORKSPACE_ALLOW_ALL))) {
            var decision = decide(hop("planner", "researcher", "search"), order);
            assertThat(decision.allowed()).isTrue();
            assertThat(decision.warnings()).extracting(w -> w.message())
                    .containsExactly("planner is watched", "researcher is watched");
        }
    }

    @Test
    void noSkill_meetsAPlatformSkillDeny_evenWhenAWorkspacePolicyAllowsTheSkill() {
        A2aPolicy platformNoRefunds = policy("p-200", null, DENY_REFUND);
        A2aPolicy workspaceRefundOk = policy("p-900", "t1", """
                rules:
                  - match: { target: "billing", skill: "refund*" }
                    effect: ALLOW
                """);
        for (List<A2aPolicy> order : List.of(List.of(workspaceRefundOk, platformNoRefunds),
                List.of(platformNoRefunds, workspaceRefundOk))) {
            A2aRequest hop = messageHop("billing", null, A2aSkillResolution.ABSENT);
            var decision = decide(hop, order);
            assertThat(decision.allowed()).isFalse();
            assertThat(decision.reason()).contains("names no skill");
            assertThat(hop.getSkillUnresolvedControls()).containsExactly("policy:p-200/rule-0");
        }
    }

    /**
     * The order across policies never changes the decision: random policy sets over a small vocabulary, each hop
     * judged against many shuffles of the same set, must give the same allow/deny, the same reported rule and the same
     * warnings every time. Fixed seeds, so a failure repeats.
     */
    @Test
    void shufflingThePolicies_neverChangesTheDecision() {
        String[] agents = {"planner", "payments-agent", "researcher", "finance-bot"};
        String[] skills = {"pay", "search", "refund_full"};
        String[] effects = {"ALLOW", "DENY", "WARN"};
        for (int seed = 0; seed < 200; seed++) {
            Random random = new Random(seed);
            List<A2aPolicy> set = new ArrayList<>();
            int policyCount = 2 + random.nextInt(4);
            for (int p = 0; p < policyCount; p++) {
                StringBuilder dsl = new StringBuilder("rules:\n");
                int ruleCount = 1 + random.nextInt(3);
                for (int r = 0; r < ruleCount; r++) {
                    String source = random.nextBoolean() ? "*" : agents[random.nextInt(agents.length)];
                    String target = random.nextBoolean() ? "*" : agents[random.nextInt(agents.length)];
                    String skill = random.nextInt(3) == 0 ? skills[random.nextInt(skills.length)] : "*";
                    dsl.append("  - match: { source: \"").append(source).append("\", target: \"").append(target)
                            .append("\", skill: \"").append(skill).append("\" }\n")
                            .append("    effect: ").append(effects[random.nextInt(effects.length)]).append('\n')
                            .append("    reason: \"p").append(p).append(" r").append(r).append("\"\n");
                }
                set.add(policy(String.format("p-%03d", p), random.nextBoolean() ? null : "t1", dsl.toString()));
            }
            List<String> expected = null;
            for (int shuffle = 0; shuffle < 6; shuffle++) {
                List<A2aPolicy> order = new ArrayList<>(set);
                Collections.shuffle(order, random);
                when(repo.findActiveForWorkspace("t1")).thenReturn(order);
                DefaultA2aPolicyEngine fresh = new DefaultA2aPolicyEngine(repo);
                List<String> got = new ArrayList<>();
                for (String source : agents) {
                    for (String target : agents) {
                        for (String skill : skills) {
                            got.add(source + "->" + target + "/" + skill + " "
                                    + summary(fresh.evaluate(hop(source, target, skill))));
                        }
                    }
                }
                if (expected == null) {
                    expected = got;
                }
                assertThat(got).as("seed %d, order %s", seed, order.stream().map(A2aPolicy::getId).toList())
                        .isEqualTo(expected);
            }
        }
    }

    private static String summary(A2aPolicyDecision d) {
        return d.allowed() + "|" + d.policyId() + "|" + d.ruleId() + "|" + d.reason() + "|"
                + (d.warnings() == null ? List.of() : d.warnings().stream().map(w -> w.policyId() + "/" + w.ruleId())
                        .toList());
    }

    /** A rule can match the session's provenance: a delegated call after untrusted content. */
    @Test
    void provenanceUntrustedMatchesOnlyAHopWhoseSessionTookInUntrustedContent() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { target: "payments", provenance: { untrusted: true } }
                    effect: DENY
                    reason: "no payment after untrusted content"
                """)));
        A2aRequest clean = hop("planner", "payments", "pay");
        clean.setProvenanceLabels(List.of());
        assertThat(engine.evaluate(clean).allowed()).isTrue();

        A2aRequest unread = hop("planner", "payments", "pay");
        assertThat(engine.evaluate(unread).allowed()).as("unread marks count as none").isTrue();

        A2aRequest afterPeer = hop("planner", "payments", "pay");
        afterPeer.setProvenanceLabels(List.of("PEER_AGENT"));
        var decision = engine.evaluate(afterPeer);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).contains("untrusted content");
    }

    /** A label narrows the rule to one kind of untrusted content. */
    @Test
    void provenanceLabelMatchesOnlyThatLabel() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { provenance: { label: peer_agent } }
                    effect: WARN
                    reason: "a peer's answer is in this session"
                """)));
        A2aRequest afterWeb = hop("planner", "writer", "draft");
        afterWeb.setProvenanceLabels(List.of("EXTERNAL_TOOL"));
        assertThat(engine.evaluate(afterWeb).hasWarnings()).isFalse();

        A2aRequest afterPeer = hop("planner", "writer", "draft");
        afterPeer.setProvenanceLabels(List.of("EXTERNAL_TOOL", "PEER_AGENT"));
        assertThat(engine.evaluate(afterPeer).hasWarnings()).isTrue();
    }

    /**
     * With the paid label list (a2a-gateway-paid registers ContextProvenance's), a label that is not one refuses
     * the policy (A2A_POLICY_ERROR), never reads as no condition.
     */
    @Test
    void anUnknownProvenanceLabelBreaksThePolicy() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { provenance: { label: PEER } }
                    effect: DENY
                """)));
        DefaultA2aPolicyEngine withLabels = new DefaultA2aPolicyEngine(repo,
                () -> List.of("USER", "MODEL_GENERATED", "TRUSTED_TOOL", "EXTERNAL_TOOL", "PEER_AGENT", "UNKNOWN_TOOL"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> withLabels.evaluate(hop("a", "b", "c")))
                .hasMessageContaining("cannot be compiled");
    }

    /** With no label list (no a2a-gateway-paid), any name compiles and matches only a part carrying it. */
    @Test
    void withNoLabelList_anyLabelNameCompiles_andMatchesOnlyThatLabel() {
        when(repo.findActiveForWorkspace("t1")).thenReturn(List.of(policy("""
                rules:
                  - match: { provenance: { label: peer } }
                    effect: DENY
                """)));
        assertThat(engine.evaluate(hop("a", "b", "c")).allowed()).isTrue();
        A2aRequest afterPeer = hop("a", "b", "c");
        afterPeer.setProvenanceLabels(List.of("PEER"));
        assertThat(engine.evaluate(afterPeer).allowed()).isFalse();
    }
}
