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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentCall;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.oauth.UpstreamOAuth;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A DELEGATED hop to an agent AgentRun runs goes without a swapped token only when it carries a verified
 * agent-call field. Any other DELEGATED agent, or a hop with no verified field, still needs the caller's token.
 */
class A2aAgentCallCredentialTest {

    private static final A2aAgentCall CALL = new A2aAgentCall("ws", "aw-bank-1", "loan-onboarding", "run-42",
            "fraud-check", "u-priya", "https://idp.bank.example", null, null, "j-1");

    @Test
    void onlyAVerifiedFieldToAnAgentRunAgent_goesWithoutASwappedToken() {
        A2aAgent agentRun = agent("urn:dvara:a2a:ws:fraud-check");
        A2aAgent elsewhere = agent("https://crm.example/api");

        assertThat(A2aUpstreamOAuth.carriedByAgentCall(agentRun, A2aRequest.builder().agentCall(CALL).build()))
                .isTrue();
        assertThat(A2aUpstreamOAuth.carriedByAgentCall(elsewhere, A2aRequest.builder().agentCall(CALL).build()))
                .isFalse();
        // A field sent but not verified is not enough.
        assertThat(A2aUpstreamOAuth.carriedByAgentCall(agentRun,
                A2aRequest.builder().agentCallHeader("unverified").build())).isFalse();
    }

    private static A2aAgent agent(String resource) {
        return A2aAgent.builder().agentId("fraud-check").workspaceId("ws").authMode(A2aAuthMode.DELEGATED)
                .upstreamOAuth(UpstreamOAuth.builder().resource(resource).build()).build();
    }
}
