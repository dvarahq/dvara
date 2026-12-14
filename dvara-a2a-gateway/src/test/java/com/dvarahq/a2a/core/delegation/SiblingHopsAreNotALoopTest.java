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
import com.dvarahq.a2a.core.filter.A2aDelegationFilter;
import com.dvarahq.a2a.core.filter.A2aLoopDetectionFilter;
import com.dvarahq.a2a.core.governance.DefaultA2aLoopDetector;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationSettings;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Parallel work is not recursion. Hops through the real chain (415), guard (520) and loop (525) filters.
 *
 * <p>Five independent {@code budget/price} calls that Planner makes from the one chain {@code [planner/plan]} used to
 * trip the session loop detector's repetition rule at the fifth: the session was killed. Identical sibling hops that
 * share a parent chain now count as one call in the loop history. Real recursion changes the parent chain each round,
 * so a ping-pong is still refused at the same hop as before.
 */
class SiblingHopsAreNotALoopTest {

    private static final String WS = "acme-travel";

    private final A2aDelegationSigner signer =
            A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private final A2aApiKeyBindingRepository bindings = mock(A2aApiKeyBindingRepository.class);
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aSessionTracker tracker = mock(A2aSessionTracker.class);
    private final DefaultA2aLoopDetector detector = new DefaultA2aLoopDetector();
    private A2aDelegation delegation;
    private A2aLoopDetectionFilter loop;
    private final List<A2aRequest> forwarded = new ArrayList<>();

    @BeforeEach
    void setUp() {
        delegation = new A2aDelegation(signer, new A2aDelegationProperties(), mock(A2aAuditWriter.class));
        delegation.setCallerAgents(new A2aCallerAgents(bindings, agents));
        when(bindings.findByApiKeyId(any())).thenReturn(Optional.empty());
        for (String a : List.of("planner", "budget", "weather", "fx")) {
            when(bindings.findByApiKeyId("k-" + a)).thenReturn(Optional.of(new A2aApiKeyBinding("k-" + a, WS, a)));
            when(agents.findByAgentIdAndWorkspaceId(a, WS)).thenReturn(Optional.of(A2aAgent.builder().agentId(a)
                    .workspaceId(WS).endpointUrl("https://" + a + ".example.com/a2a").authMode(A2aAuthMode.STORED)
                    .status(A2aAgentStatus.ACTIVE).build()));
        }
        loop = new A2aLoopDetectionFilter(detector, tracker, mock(A2aAuditWriter.class));
    }

    private void settings(A2aDelegationMode mode, A2aDelegationCycleRule rule) {
        A2aDelegationSettings s = new A2aDelegationSettings(mode, rule, 8, false);
        delegation.setWorkspaceSettings(ws -> s);
    }

    private String chain(String session, String... entries) {
        long now = Instant.now().getEpochSecond();
        return signer.sign(new A2aDelegationChain(2, WS, session,
                Arrays.stream(entries).map(A2aDelegationChain.Hop::fromV1).toList(), now, now + 900));
    }

    private static A2aRequest hop(String session, String keyId, String target, String skill, String token) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "work")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().workspaceId(WS).apiKeyId(keyId).sessionId(session).traceId("tr")
                .targetAgentId(target).skill(skill).operation("message/send").params(params)
                .delegationToken(token).build();
    }

    /** The status, or the refusal's code. */
    private String send(A2aRequest request) {
        List<A2aFilter> filters = new ArrayList<>(List.of(new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation), loop));
        filters.add(new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                forwarded.add(r);
                return A2aResponse.builder().httpStatus(200).build();
            }

            @Override
            public int order() {
                return 1000;
            }
        });
        try {
            A2aResponse response = new DefaultA2aFilterChain(filters).doFilter(request);
            return response.getErrorCode() != null ? response.getErrorCode() : String.valueOf(response.getHttpStatus());
        } catch (GatewayException e) {
            return e.getCode();
        }
    }

    @Test
    void fiveIndependentSiblingBranchesAreAllServed() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL);
        String toPlanner = chain("trip-42", "planner::plan");
        List<String> outcomes = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            outcomes.add(send(hop("trip-42", "k-planner", "budget", "price", toPlanner)));
        }
        assertThat(outcomes).as("five legal sibling branches [planner/plan] -> budget/price").containsOnly("200");
        verify(tracker, never()).killSession(anyString(), anyString());
    }

    @Test
    void interleavedSiblingsAndTheirChildrenAreNotACycle() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL);
        String toPlanner = chain("trip-43", "planner::plan");
        String toBudget = chain("trip-43", "planner::plan", "budget::price");
        List<String> outcomes = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            outcomes.add(send(hop("trip-43", "k-planner", "budget", "price", toPlanner)));
            outcomes.add(send(hop("trip-43", "k-planner", "weather", "forecast", toPlanner)));
            outcomes.add(send(hop("trip-43", "k-budget", "fx", "convert", toBudget)));
        }
        assertThat(outcomes).as("Planner fans out to Budget and Weather four times; each Budget asks FX")
                .containsOnly("200");
    }

    /**
     * The ping-pong of the design page, each agent forwarding the chain it was given, in observe mode so the guard lets
     * it through: the backstop still refuses it at hop 7, the same hop as before.
     */
    @Test
    void aRealPlannerBudgetPlannerLoopIsStillRefusedAtHop7() {
        settings(A2aDelegationMode.OBSERVE, A2aDelegationCycleRule.AGENT);
        List<String> outcomes = new ArrayList<>();
        outcomes.add(send(hop("trip-44", "k-app", "planner", "plan", null)));
        for (int n = 2; n <= 8 && "200".equals(outcomes.getLast()); n++) {
            String token = forwarded.getLast().getOutboundDelegation();
            outcomes.add(n % 2 == 0 ? send(hop("trip-44", "k-planner", "budget", "price", token))
                    : send(hop("trip-44", "k-budget", "planner", "itinerary", token)));
        }
        assertThat(outcomes).containsExactly("200", "200", "200", "200", "200", "200", "A2A_LOOP_DETECTED");
    }

    /**
     * Budget drops its chain each time, so Planner's call to Budget arrives with the same chain every round: the same
     * call and the same parent, like a sibling. A hop with no chain between them means they are not siblings, so the
     * loop is still refused at hop 7.
     */
    @Test
    void aLoopWhereOneAgentDropsTheChainIsStillRefusedAtHop7() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL);
        List<String> outcomes = new ArrayList<>();
        outcomes.add(send(hop("trip-45", "k-app", "planner", "plan", null)));
        for (int n = 2; n <= 8 && "200".equals(outcomes.getLast()); n++) {
            String token = forwarded.getLast().getOutboundDelegation();
            outcomes.add(n % 2 == 0 ? send(hop("trip-45", "k-planner", "budget", "price", token))
                    : send(hop("trip-45", "k-budget", "planner", "itinerary", null)));
        }
        assertThat(outcomes).containsExactly("200", "200", "200", "200", "200", "200", "A2A_LOOP_DETECTED");
    }

    @Test
    void aLoopWithNoChainIsStillRefusedAtTheSameHop() {
        settings(A2aDelegationMode.OFF, A2aDelegationCycleRule.AGENT_SKILL);
        List<String> outcomes = new ArrayList<>();
        for (int n = 1; n <= 8 && (outcomes.isEmpty() || "200".equals(outcomes.getLast())); n++) {
            outcomes.add(n % 2 == 1 ? send(hop("trip-46", "k-app", "planner", "itinerary", null))
                    : send(hop("trip-46", "k-app", "budget", "price", null)));
        }
        assertThat(outcomes).containsExactly("200", "200", "200", "200", "200", "A2A_LOOP_DETECTED");
    }

    /** The hop rate (60 a minute) is overload, not a loop: its own code, and the session goes on. */
    @Test
    void theHopRateIsRefusedWithItsOwnCodeAndDoesNotKillTheSession() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL);
        String toPlanner = chain("trip-47", "planner::plan");
        List<String> outcomes = new ArrayList<>();
        for (int i = 0; i < 61; i++) {
            outcomes.add(send(hop("trip-47", "k-planner", "budget", "price", toPlanner)));
        }
        assertThat(outcomes.subList(0, 60)).containsOnly("200");
        assertThat(outcomes.get(60)).isEqualTo("A2A_SESSION_RATE_LIMITED");
        verify(tracker, never()).killSession(anyString(), anyString());
    }
}
