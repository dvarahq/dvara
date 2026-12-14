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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.a2a.core.chain.DefaultA2aFilterChain;
import com.dvarahq.a2a.core.filter.A2aDelegationChainFilter;
import com.dvarahq.a2a.core.filter.A2aPolicyFilter;
import com.dvarahq.a2a.core.governance.DefaultA2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aPolicy;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyStatus;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which agent is calling: the signed chain first, the API key's binding second. */
class A2aCallerAgentTest {

    private static final long NOW = 1_790_000_000L;
    private static final String WS = "acme-travel";

    private final A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private final A2aApiKeyBindingRepository bindings = mock(A2aApiKeyBindingRepository.class);
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aDelegationProperties properties = new A2aDelegationProperties();
    private A2aDelegation delegation;

    @BeforeEach
    void setUp() {
        delegation = new A2aDelegation(signer, properties, mock(A2aAuditWriter.class), () -> NOW);
        delegation.setCallerAgents(new A2aCallerAgents(bindings, agents));
        when(bindings.findByApiKeyId(any())).thenReturn(Optional.empty());
        for (String agent : List.of("planner", "budget")) {
            when(agents.findByAgentIdAndWorkspaceId(agent, WS)).thenReturn(Optional.of(
                    A2aAgent.builder().agentId(agent).workspaceId(WS).status(A2aAgentStatus.ACTIVE).build()));
        }
    }

    private void bind(String keyId, String workspace, String agent) {
        when(bindings.findByApiKeyId(keyId)).thenReturn(Optional.of(new A2aApiKeyBinding(keyId, workspace, agent)));
    }

    private String chain(String... entries) {
        return signer.sign(new A2aDelegationChain(2, WS, "trip-42", java.util.Arrays.stream(entries).map(A2aDelegationChain.Hop::fromV1).toList(), NOW, NOW + 900));
    }

    private static A2aRequest hop(String keyId, String target, String token) {
        return A2aRequest.builder().workspaceId(WS).apiKeyId(keyId).principal("acme-agents-prod")
                .sessionId("trip-42").targetAgentId(target).skill("itinerary").delegationToken(token).build();
    }

    /**
     * A chain can leak (a peer echoes it back to its caller), so it names no caller on its own. An unbound key
     * that brings one keeps it for the cycle and depth rules, and stays a user's or an app's key.
     */
    @Test
    void aChainDoesNotNameItsLastAgentAsTheCallerForAnUnboundKey() {
        A2aRequest request = hop("k-shared", "planner", chain("planner::plan", "budget::price"));

        assertThat(delegation.admit(request)).isEmpty();
        assertThat(request.getSourceAgentId()).isNull();
        assertThat(request.getBoundAgentId()).isNull();
        assertThat(request.getDelegation()).as("the chain is still kept for the guard").isNotNull();
        assertThat(request.getDelegation().labels()).containsExactly("planner::plan", "budget::price");
    }

    /**
     * The issue's example. acme-travel allows only budget to call payments. The app key acme-app is not bound to
     * any agent. It called budget, and budget's task history handed back the token the gateway gave budget. Replayed
     * with no session header (so the session always matches), it used to make acme-app act as budget for 15 minutes.
     */
    @Test
    void anUnboundKeyReplayingBudgetsChainIsNotTakenForBudget() {
        A2aPolicyRepository policies = mock(A2aPolicyRepository.class);
        when(policies.findActiveForWorkspace(WS)).thenReturn(List.of(A2aPolicy.builder().id("p-pay").workspaceId(WS)
                .name("only budget pays").status(A2aPolicyStatus.ACTIVE).version(1).dsl("""
                        rules:
                          - match: { source: budget, target: payments }
                            effect: ALLOW
                          - match: { source: "*", target: payments }
                            effect: DENY
                            reason: Only budget may call payments
                        """).build()));
        when(agents.findByAgentIdAndWorkspaceId("payments", WS)).thenReturn(Optional.of(
                A2aAgent.builder().agentId("payments").workspaceId(WS).status(A2aAgentStatus.ACTIVE).build()));
        List<A2aRequest> reached = new ArrayList<>();
        List<A2aFilter> filters = List.of(new A2aDelegationChainFilter(delegation),
                new A2aPolicyFilter(new DefaultA2aPolicyEngine(policies)), terminal(reached));
        String leaked = chain("budget::price");

        A2aRequest replay = hop("k-acme-app", "payments", leaked);
        A2aResponse response = new DefaultA2aFilterChain(filters).doFilter(replay);

        assertThat(replay.getSourceAgentId()).as("acme-app is not budget").isNull();
        assertThat(response.getErrorCode()).as("the source: budget rule does not match").isEqualTo("A2A_POLICY_DENIED");
        assertThat(reached).as("payments never called").isEmpty();

        // The key bound to budget, with the same chain, is still budget, and is allowed.
        bind("k-budget", WS, "budget");
        A2aRequest real = hop("k-budget", "payments", leaked);
        assertThat(new DefaultA2aFilterChain(filters).doFilter(real).getHttpStatus()).isEqualTo(200);
        assertThat(real.getSourceAgentId()).isEqualTo("budget");
        assertThat(reached).singleElement().isSameAs(real);
    }

    /** The chain from an unbound key still drives the cycle rule: its agents are known, only not its caller. */
    @Test
    void anUnboundKeysChainStillDrivesTheCycleAndDepthRules() {
        properties.setCycleRule(com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule.AGENT);
        A2aRequest bounce = hop("k-shared", "planner", chain("planner::plan", "budget::price"));
        assertThat(delegation.admit(bounce)).isEmpty();
        assertThat(delegation.guard(bounce)).get().extracting(A2aResponse::getErrorCode)
                .isEqualTo("A2A_DELEGATION_CYCLE");

        properties.setMaxDepth(2);
        A2aRequest deep = hop("k-shared", "fx", chain("planner::plan", "budget::price"));
        assertThat(delegation.admit(deep)).isEmpty();
        assertThat(delegation.guard(deep)).get().extracting(A2aResponse::getErrorCode)
                .isEqualTo("A2A_DELEGATION_DEPTH_EXCEEDED");
    }

    private static A2aFilter terminal(List<A2aRequest> reached) {
        return new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                reached.add(r);
                return A2aResponse.builder().httpStatus(200).build();
            }

            @Override
            public int order() {
                return 1000;
            }
        };
    }

    @Test
    void aKeyBoundToAnAgentNamesItWhenNoChainCame() {
        bind("k-budget", WS, "budget");
        A2aRequest request = hop("k-budget", "planner", null);

        assertThat(delegation.admit(request)).isEmpty();
        assertThat(request.getSourceAgentId()).isEqualTo("budget");
        assertThat(request.getBoundAgentId()).isEqualTo("budget");
    }

    @Test
    void aBoundKeyCarryingAChainItsAgentAgreesWithIsAccepted() {
        bind("k-budget", WS, "budget");
        A2aRequest request = hop("k-budget", "planner", chain("planner::plan", "budget::price"));

        assertThat(delegation.admit(request)).isEmpty();
        assertThat(request.getSourceAgentId()).isEqualTo("budget");
    }

    /** The chain was handed to planner; budget's key replaying it is refused. */
    @Test
    void aBoundKeyCarryingAnotherAgentsChainIsRefused() {
        bind("k-budget", WS, "budget");
        A2aRequest request = hop("k-budget", "fx", chain("user-app::start", "planner::plan"));

        Optional<A2aResponse> refusal = delegation.admit(request);
        assertThat(refusal).isPresent();
        assertThat(refusal.get().getHttpStatus()).isEqualTo(403);
        assertThat(refusal.get().getErrorCode()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID");
        assertThat(refusal.get().getErrorMessage()).contains("another agent");
    }

    @Test
    void neitherSourceLeavesTheCallerAUserOrAnApp() {
        A2aRequest request = hop("k-app", "planner", null);

        assertThat(delegation.admit(request)).isEmpty();
        assertThat(request.getSourceAgentId()).isNull();
    }

    @Test
    void aBindingToADisabledOrDeletedAgentBindsNothing() {
        bind("k-old", WS, "retired");
        when(agents.findByAgentIdAndWorkspaceId("retired", WS)).thenReturn(Optional.of(
                A2aAgent.builder().agentId("retired").workspaceId(WS).status(A2aAgentStatus.DISABLED).build()));
        bind("k-gone", WS, "deleted");
        when(agents.findByAgentIdAndWorkspaceId("deleted", WS)).thenReturn(Optional.empty());

        A2aRequest archived = hop("k-old", "planner", null);
        A2aRequest deleted = hop("k-gone", "planner", null);
        delegation.admit(archived);
        delegation.admit(deleted);

        assertThat(archived.getSourceAgentId()).isNull();
        assertThat(deleted.getBoundAgentId()).isNull();
    }

    @Test
    void aBindingFromAnotherWorkspaceIsIgnored() {
        bind("k-x", "globex", "budget");
        A2aRequest request = hop("k-x", "planner", null);

        delegation.admit(request);
        assertThat(request.getSourceAgentId()).isNull();
    }

    /** The binding is identity, not the guard: with mode off it still names the caller. */
    @Test
    void withModeOffTheBindingStillNamesTheCaller() {
        properties.setMode(A2aDelegationMode.OFF);
        bind("k-budget", WS, "budget");
        A2aRequest request = hop("k-budget", "planner", chain("user-app::start", "planner::plan"));

        assertThat(delegation.admit(request)).isEmpty();
        assertThat(request.getSourceAgentId()).isEqualTo("budget");
    }

    /**
     * The issue's policy, which never matched because the source was the API key's name: now it refuses
     * budget -> planner, for budget's bound key with or without its chain. An unbound key carrying budget's
     * chain is not budget, so the rule does not match it.
     */
    @Test
    void aSourceRuleMatchesTheCallingAgentNotTheKeyName() {
        A2aPolicyRepository policies = mock(A2aPolicyRepository.class);
        when(policies.findActiveForWorkspace(WS)).thenReturn(List.of(A2aPolicy.builder().id("p1").workspaceId(WS)
                .name("no bounce").status(A2aPolicyStatus.ACTIVE).version(1).dsl("""
                        rules:
                          - match: { source: budget, target: planner }
                            effect: DENY
                            reason: Budget must not delegate back to Planner
                        """).build()));
        List<A2aRequest> reached = new ArrayList<>();
        A2aFilter terminal = new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                reached.add(r);
                return A2aResponse.builder().httpStatus(200).build();
            }

            @Override
            public int order() {
                return 1000;
            }
        };
        List<A2aFilter> filters = List.of(new A2aDelegationChainFilter(delegation),
                new A2aPolicyFilter(new DefaultA2aPolicyEngine(policies)), terminal);

        A2aResponse unboundWithChain = new DefaultA2aFilterChain(filters)
                .doFilter(hop("k-shared", "planner", chain("planner::plan", "budget::price")));
        bind("k-budget", WS, "budget");
        A2aResponse viaChain = new DefaultA2aFilterChain(filters)
                .doFilter(hop("k-budget", "planner", chain("planner::plan", "budget::price")));
        A2aResponse viaKey = new DefaultA2aFilterChain(filters).doFilter(hop("k-budget", "planner", null));
        A2aResponse otherTarget = new DefaultA2aFilterChain(filters).doFilter(hop("k-budget", "fx", null));

        assertThat(viaChain.getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
        assertThat(viaKey.getErrorCode()).isEqualTo("A2A_POLICY_DENIED");
        assertThat(unboundWithChain.getHttpStatus()).as("an unbound key is not budget").isEqualTo(200);
        assertThat(otherTarget.getHttpStatus()).isEqualTo(200);
        assertThat(reached).extracting(A2aRequest::getTargetAgentId).containsExactly("planner", "fx");
    }
}
