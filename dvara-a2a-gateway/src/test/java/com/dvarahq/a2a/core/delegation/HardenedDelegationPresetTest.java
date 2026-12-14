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
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationSettings;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The hardened preset, in which an agent cannot reset its chain by dropping it, and the per-key "may start
 * chains" flag, which lets a bound agent still start its own work. Through the real chain (415) and guard (520)
 * filters.
 *
 * <p>Before: there was no preset, so a workspace that asked for it got today's defaults, and a bound agent dropping
 * its chain restarted at depth 2. With {@code require-chain-for-agents} on, a bound agent could start no chain at all.
 */
class HardenedDelegationPresetTest {

    private static final String WS = "acme-travel";
    private static final String SESSION = "trip-42";

    private final A2aDelegationSigner signer =
            A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private final A2aApiKeyBindingRepository bindings = mock(A2aApiKeyBindingRepository.class);
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private A2aDelegationProperties properties;
    private A2aDelegation delegation;
    private final List<A2aRequest> forwarded = new ArrayList<>();

    @BeforeEach
    void setUp() {
        properties = new A2aDelegationProperties();
        delegation = new A2aDelegation(signer, properties, mock(A2aAuditWriter.class));
        delegation.setCallerAgents(new A2aCallerAgents(bindings, agents));
        when(bindings.findByApiKeyId(any())).thenReturn(Optional.empty());
        when(bindings.findByApiKeyId("k-budget")).thenReturn(Optional.of(new A2aApiKeyBinding("k-budget", WS, "budget")));
        when(bindings.findByApiKeyId("k-planner")).thenReturn(Optional.of(new A2aApiKeyBinding("k-planner", WS, "planner")));
        // Planner's key for starting its own work: bound to planner and allowed to start chains.
        when(bindings.findByApiKeyId("k-planner-root"))
                .thenReturn(Optional.of(new A2aApiKeyBinding("k-planner-root", WS, "planner", true)));
        for (String a : List.of("planner", "budget")) {
            when(agents.findByAgentIdAndWorkspaceId(a, WS)).thenReturn(Optional.of(A2aAgent.builder().agentId(a)
                    .workspaceId(WS).endpointUrl("https://" + a + ".example.com/a2a").authMode(A2aAuthMode.STORED)
                    .status(A2aAgentStatus.ACTIVE).build()));
        }
    }

    /** The workspace's own keys, read as the gateway reads them from its bundle. */
    private void workspace(String... pairs) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            metadata.put(pairs[i], pairs[i + 1]);
        }
        delegation.setWorkspaceSettings(ws -> A2aDelegationSettings.over(metadata, properties.defaults()));
    }

    private String chain(String session, String... entries) {
        long now = Instant.now().getEpochSecond();
        return signer.sign(new A2aDelegationChain(2, WS, session,
                Arrays.stream(entries).map(A2aDelegationChain.Hop::fromV1).toList(), now, now + 900));
    }

    private static A2aRequest hop(String keyId, String target, String skill, String token) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "work")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().workspaceId(WS).apiKeyId(keyId).sessionId(SESSION).traceId("tr")
                .targetAgentId(target).skill(skill).operation("message/send").params(params)
                .delegationToken(token).build();
    }

    private A2aResponse send(A2aRequest request) {
        List<A2aFilter> filters = new ArrayList<>(List.of(new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation)));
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
        return new DefaultA2aFilterChain(filters).doFilter(request);
    }

    private List<String> forwardedChain() {
        return signer.verify(forwarded.getLast().getOutboundDelegation()).chain().agents();
    }

    @Test
    void hardened_aBoundAgentThatDropsItsChainIsRefused() {
        workspace("a2a.delegation.preset", "hardened");
        A2aResponse r = send(hop("k-budget", "planner", "itinerary", null));
        assertThat(r.getHttpStatus()).isEqualTo(403);
        assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_CHAIN_REQUIRED");
        assertThat(forwarded).as("never reached the peer").isEmpty();
    }

    @Test
    void hardened_aBlankChainIsNoChain() {
        workspace("a2a.delegation.preset", "hardened");
        assertThat(send(hop("k-budget", "planner", "itinerary", "   ")).getErrorCode())
                .isEqualTo("A2A_DELEGATION_CHAIN_REQUIRED");
    }

    @Test
    void hardened_usesTheAgentRule_theFirstBounceIsRefused() {
        workspace("a2a.delegation.preset", "hardened");
        A2aResponse r = send(hop("k-budget", "planner", "itinerary", chain(SESSION, "planner::plan", "budget::price")));
        assertThat(r.getHttpStatus()).isEqualTo(409);
        assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
    }

    @Test
    void hardened_winsOverTheTwoKeysItSets() {
        workspace("a2a.delegation.preset", "hardened",
                "a2a.delegation.cycle-rule", "agent-skill", "a2a.delegation.require-chain-for-agents", "false");
        assertThat(send(hop("k-budget", "planner", "itinerary", null)).getErrorCode())
                .isEqualTo("A2A_DELEGATION_CHAIN_REQUIRED");
        assertThat(send(hop("k-budget", "planner", "itinerary", chain(SESSION, "planner::plan", "budget::price")))
                .getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
    }

    @Test
    void hardened_aKeyThatMayStartChainsStartsItsAgentsOwnWork() {
        workspace("a2a.delegation.preset", "hardened");
        assertThat(send(hop("k-planner-root", "budget", "price", null)).getHttpStatus()).isEqualTo(200);
        assertThat(forwardedChain()).as("a new root, seeded with the key's agent").containsExactly("planner", "budget");
    }

    @Test
    void chainsRequired_aKeyThatMayStartChainsStartsAChain_theOtherKeyOfTheSameAgentDoesNot() {
        workspace("a2a.delegation.require-chain-for-agents", "true");
        assertThat(send(hop("k-planner-root", "budget", "price", null)).getHttpStatus()).isEqualTo(200);
        assertThat(send(hop("k-planner", "budget", "price", null)).getErrorCode())
                .isEqualTo("A2A_DELEGATION_CHAIN_REQUIRED");
    }

    @Test
    void aKeyThatMayStartChainsCannotBringAChainOfAnotherSession() {
        workspace("a2a.delegation.preset", "hardened");
        A2aResponse r = send(hop("k-planner-root", "budget", "price", chain("another-session", "planner::plan")));
        assertThat(r.getHttpStatus()).isEqualTo(403);
        assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID");
    }

    @Test
    void anUnboundKeyStillStartsAChainUnderHardened() {
        workspace("a2a.delegation.preset", "hardened");
        assertThat(send(hop("k-app", "planner", "plan", null)).getHttpStatus()).isEqualTo(200);
        assertThat(forwardedChain()).containsExactly("planner");
    }

    @Test
    void hardenedInObserveMode_recordsTheWouldRefuseAndLetsTheHopThrough() {
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.mode", "observe");
        A2aRequest request = hop("k-budget", "planner", "itinerary", null);
        assertThat(send(request).getHttpStatus()).isEqualTo(200);
        assertThat(request.getDelegationWouldRefuse()).isEqualTo("chain_required");
    }

    @Test
    void theDefaultsAreUnchanged_aBoundAgentThatDropsItsChainRestartsAtTheSeed() {
        workspace();
        assertThat(send(hop("k-budget", "planner", "itinerary", null)).getHttpStatus()).isEqualTo(200);
        assertThat(forwardedChain()).containsExactly("budget", "planner");
        assertThat(send(hop("k-budget", "planner", "itinerary", chain(SESSION, "planner::plan", "budget::price")))
                .getHttpStatus()).as("agent-skill: a return under another skill").isEqualTo(200);
    }

    @Test
    void anUnknownPresetIsReadAsTheDefault() {
        workspace("a2a.delegation.preset", "extreme");
        assertThat(send(hop("k-budget", "planner", "itinerary", null)).getHttpStatus()).isEqualTo(200);
        assertThat(A2aDelegationSettings.problems(Map.of("a2a.delegation.preset", "extreme")))
                .as("but a write of it is refused").isNotEmpty();
    }

    // --- root keys only start chains ---

    /** An onward hop: Planner was handed work by Orchestrator and passes it on, so it arrives with a chain. */
    private A2aRequest onwardHop(String keyId) {
        return hop(keyId, "budget", "price", chain(SESSION, "orchestrator::plan", "planner::plan"));
    }

    @Test
    void rootKeysStartOnly_aRootKeyOnAnOnwardHopIsRefused() {
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.root-keys-start-only", "true");
        A2aResponse r = send(onwardHop("k-planner-root"));
        assertThat(r.getHttpStatus()).isEqualTo(403);
        assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_ROOT_KEY_ONWARD");
        assertThat(r.getErrorMessage()).contains("planner's ordinary key");
        assertThat(forwarded).as("refused before the hop is forwarded").isEmpty();
    }

    @Test
    void rootKeysStartOnly_theRootKeyStillStartsItsAgentsOwnWork_andTheOrdinaryKeyPassesWorkOn() {
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.root-keys-start-only", "true");
        assertThat(send(hop("k-planner-root", "budget", "price", null)).getHttpStatus()).isEqualTo(200);
        assertThat(forwardedChain()).containsExactly("planner", "budget");
        assertThat(send(onwardHop("k-planner")).getHttpStatus()).isEqualTo(200);
        assertThat(forwardedChain()).containsExactly("orchestrator", "planner", "budget");
    }

    @Test
    void rootKeysStartOnly_withoutTheTick_aRootKeyStillPassesWorkOn() {
        workspace("a2a.delegation.preset", "hardened");
        assertThat(send(onwardHop("k-planner-root")).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void rootKeysStartOnly_appliesUnderTheHardenedPresetOnly() {
        workspace("a2a.delegation.preset", "standard", "a2a.delegation.require-chain-for-agents", "true",
                "a2a.delegation.root-keys-start-only", "true");
        assertThat(send(onwardHop("k-planner-root")).getHttpStatus()).isEqualTo(200);
        assertThat(A2aDelegationSettings.over(Map.of("a2a.delegation.root-keys-start-only", "true"),
                properties.defaults()).rootKeysStartOnly()).isFalse();
    }

    @Test
    void rootKeysStartOnly_inObserveMode_recordsTheWouldRefuse() {
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.root-keys-start-only", "true",
                "a2a.delegation.mode", "observe");
        A2aRequest request = onwardHop("k-planner-root");
        assertThat(send(request).getHttpStatus()).isEqualTo(200);
        assertThat(request.getDelegationWouldRefuse()).isEqualTo("root_key_onward");
    }

    @Test
    void rootKeysStartOnly_isStrictOnWrite_andLenientOnRead() {
        assertThat(A2aDelegationSettings.problems(Map.of("a2a.delegation.root-keys-start-only", "yes")))
                .containsExactly("a2a.delegation.root-keys-start-only must be true or false, not 'yes'");
        assertThat(A2aDelegationSettings.canonical("a2a.delegation.root-keys-start-only", "TRUE")).isEqualTo("true");
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.root-keys-start-only", "yes");
        assertThat(send(onwardHop("k-planner-root")).getHttpStatus()).as("a bad value keeps the default").isEqualTo(200);
    }

    @Test
    void rootKeysStartOnly_theFleetDefaultApplies() {
        properties.setPreset(com.dvarahq.gateway.core.a2a.A2aDelegationPreset.HARDENED);
        properties.setRootKeysStartOnly(true);
        workspace();
        assertThat(send(onwardHop("k-planner-root")).getErrorCode()).isEqualTo("A2A_DELEGATION_ROOT_KEY_ONWARD");
    }
}
