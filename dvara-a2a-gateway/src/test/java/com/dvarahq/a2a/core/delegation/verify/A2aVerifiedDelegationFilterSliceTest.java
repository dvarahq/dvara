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

import com.dvarahq.a2a.core.DefaultA2aGatewayService;
import com.dvarahq.a2a.core.delegation.A2aDelegationProperties;
import com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck;
import com.dvarahq.a2a.core.delegation.block.DelegationBlock;
import com.dvarahq.a2a.core.delegation.block.DelegationChain;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.MapResolver;
import com.dvarahq.a2a.core.filter.A2aDelegationChainFilter;
import com.dvarahq.a2a.core.filter.A2aMessageSizeFilter;
import com.dvarahq.a2a.core.filter.A2aPolicyFilter;
import com.dvarahq.a2a.core.filter.A2aSessionKillFilter;
import com.dvarahq.a2a.core.filter.A2aVerifiedDelegationFilter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.WORKSPACE;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.grant;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tier 2: the filter at 430 in the governance chain, before policy (450). A hop the verified grants do
 * not admit is refused even when workspace policy allows everything, and policy never sees it; a hop they admit
 * reaches policy with the grants stamped, and policy can still refuse it (narrow, never widen).
 */
class A2aVerifiedDelegationFilterSliceTest {

    private static final Agent ORCHESTRATOR = Agent.generate("orchestrator");
    private static final Agent BILLING = Agent.generate("billing-agent");

    /** What policy saw, and whether the hop reached the peer. */
    private final List<A2aVerifiedDelegation> policySaw = new ArrayList<>();
    private final List<String> reachedPeer = new ArrayList<>();

    private DefaultA2aGatewayService service(A2aPolicyDecision decision) {
        return service(decision, com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings.NONE);
    }

    private DefaultA2aGatewayService service(A2aPolicyDecision decision,
                                              com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings settings) {
        A2aVerifiedDelegationCheck check = new A2aVerifiedDelegationCheck(
                new MapResolver().pin(ORCHESTRATOR).pin(BILLING),
                new A2aVerifiedDelegationCheckTest.InMemoryAgents(), new A2aDelegationProperties());
        check.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        check.setWorkspaceSettings(id -> settings);
        A2aFilter terminal = new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
                reachedPeer.add(request.getSkill());
                return A2aResponse.builder().httpStatus(200).body(Map.of("result", "ok")).build();
            }

            @Override
            public int order() {
                return 1000;
            }
        };
        A2aPolicyFilter policy = new A2aPolicyFilter(request -> {
            policySaw.add(request.getVerifiedDelegation());
            return decision;
        });
        // Out of order on purpose: the service sorts by order().
        return new DefaultA2aGatewayService(List.of(terminal, policy, new A2aVerifiedDelegationFilter(check)));
    }

    private static String chain(String leafSkill) {
        DelegationBlock root = block(ORCHESTRATOR, claims("orchestrator", "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-*", "*")), null, "b-1"));
        DelegationBlock leaf = block(BILLING, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", leafSkill)), DelegationCodec.parentDigest(root), "b-2"));
        return DelegationCodec.encodeHeaderValue(DelegationChain.of(root, leaf));
    }

    private static A2aRequest hop(String header, String skill) {
        return A2aRequest.builder().workspaceId(WORKSPACE).targetAgentId("payments-eu").operation("message/send")
                .skill(skill).skillResolution(A2aSkillResolution.RESOLVED).delegationChainHeader(header).build();
    }

    @Test
    void aSkillOutsideTheGrantIsRefused_evenWhenPolicyAllowsEverything() {
        A2aResponse response = service(A2aPolicyDecision.ALLOW).execute(hop(chain("refund"), "transfer"));

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_DELEGATION_INVALID");
        assertThat(policySaw).as("refused before policy").isEmpty();
        assertThat(reachedPeer).isEmpty();
    }

    @Test
    void aGrantedSkillReachesPolicyWithTheVerifiedGrantsStamped() {
        A2aResponse response = service(A2aPolicyDecision.ALLOW).execute(hop(chain("refund"), "refund"));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(policySaw).hasSize(1);
        assertThat(policySaw.getFirst()).isNotNull();
        assertThat(policySaw.getFirst().grants()).containsExactly(
                new A2aVerifiedDelegation.Grant("dvara-a2a-skill", "payments-eu", "refund"));
        assertThat(reachedPeer).containsExactly("refund");
    }

    @Test
    void policyCanStillRefuseAHopTheGrantsAdmit() {
        A2aResponse response = service(A2aPolicyDecision.deny("no refunds today"))
                .execute(hop(chain("refund"), "refund"));

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
        assertThat(reachedPeer).isEmpty();
    }

    @Test
    void aHopWithNoChainIsGovernedAsBefore() {
        A2aResponse response = service(A2aPolicyDecision.ALLOW).execute(hop(null, "transfer"));

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(policySaw).hasSize(1);
        assertThat(policySaw.getFirst()).as("no grants stamped").isNull();
        assertThat(reachedPeer).containsExactly("transfer");
    }

    /** Require-verified: a bearer token is refused at 430, before policy, even when policy allows all. */
    @Test
    void requireVerified_refusesABearerTokenBeforePolicy() {
        A2aRequest request = hop(null, "refund");
        request.setDelegatedToken("opaque-obo-token");

        A2aResponse response = service(A2aPolicyDecision.ALLOW,
                new com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings(0, true)).execute(request);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_DELEGATION_INVALID");
        assertThat(response.getErrorDetail()).containsEntry("reason", "unverified");
        assertThat(policySaw).as("refused before policy").isEmpty();
        assertThat(reachedPeer).isEmpty();
    }

    @Test
    void requireVerifiedOff_aBearerTokenIsGovernedAsBefore() {
        A2aRequest request = hop(null, "refund");
        request.setDelegatedToken("opaque-obo-token");

        A2aResponse response = service(A2aPolicyDecision.ALLOW).execute(request);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(reachedPeer).containsExactly("refund");
    }

    @Test
    void theFilterRunsAfterTheGatewaysOwnChainAndTheSessionKill_andBeforeSizeAndPolicy() {
        int order = new A2aVerifiedDelegationFilter(null).order();

        assertThat(order).isEqualTo(430)
                .isGreaterThan(new A2aDelegationChainFilter(null).order())
                .isGreaterThan(new A2aSessionKillFilter(null).order())
                .isLessThan(new A2aMessageSizeFilter(1).order())
                .isLessThan(new A2aPolicyFilter(null).order());
    }
}
