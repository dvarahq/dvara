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
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** A hop to a peer that offers no interface the gateway can use is refused, and nothing is sent. */
class A2aPeerProtocolFilterTest {

    private final A2aPeerProtocolFilter filter = new A2aPeerProtocolFilter();

    private static A2aRequest hop(A2aPeerProtocol chosen) {
        A2aAgent agent = A2aAgent.builder().agentId("researcher").peerProtocol(chosen).build();
        return A2aRequest.builder().targetAgentId("researcher").resolvedAgent(agent).build();
    }

    @Test
    void aRefusedChoiceEndsTheHopWith502_namingWhatThePeerOffers() {
        AtomicBoolean sent = new AtomicBoolean();
        A2aResponse response = filter.filter(hop(A2aPeerProtocol.refused("JSONRPC 1.0 (A2A 1.0 is not served)")),
                r -> { sent.set(true); return null; });

        assertThat(sent).isFalse();
        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_PEER_PROTOCOL_UNSUPPORTED");
        assertThat(response.getErrorMessage())
                .contains("'researcher'")
                .contains("It offers: JSONRPC 1.0 (A2A 1.0 is not served)");
    }

    @Test
    void aChosenInterfaceOrNoChoicePassesOn() {
        AtomicBoolean sent = new AtomicBoolean();
        filter.filter(hop(A2aPeerProtocol.v03(A2aPeerProtocol.Source.V03_CARD)), r -> { sent.set(true); return null; });
        assertThat(sent).isTrue();

        sent.set(false);
        filter.filter(hop(null), r -> { sent.set(true); return null; });
        assertThat(sent).isTrue();
    }

    @Test
    void itRunsAfterTheAuditFilterAndBeforeTheDelegationChain() {
        assertThat(filter.order()).isGreaterThan(410).isLessThan(415);   // audit 410, delegation chain 415
    }
}
