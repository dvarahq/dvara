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

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Order 412: refuses a hop to a peer whose Agent Card offers no interface the gateway can use, with
 * {@code 502 A2A_PEER_PROTOCOL_UNSUPPORTED} and the list of what the peer offers. Nothing is sent to the peer. A
 * chosen interface whose URL failed its checks is refused the same way, with {@code 502 A2A_PEER_URL_REFUSED}.
 *
 * <p>The registry filter (400) makes the choice; this filter only acts on it. After the audit filter (410), so the
 * refusal is a hop with its row and its audit event, and before everything that decides on the message, since a hop
 * that cannot be sent needs no policy, scan or approval. 502, as for a peer that refuses the version it is sent: the
 * caller did nothing wrong.
 */
public class A2aPeerProtocolFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aPeerProtocolFilter.class);

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        A2aAgent agent = request.getResolvedAgent();
        A2aPeerProtocol chosen = agent != null ? agent.getPeerProtocol() : null;
        if (chosen != null && chosen.isRefused()) {
            log.warn("A2A hop refused: agent={} {}: {} trace_id={}", request.getTargetAgentId(),
                    A2aPeerProtocol.URL_REFUSED_CODE.equals(chosen.refusalCode())
                            ? "has a card URL that failed its checks" : "offers no interface this gateway can use",
                    chosen.refusal(), request.getTraceId());
            return A2aErrors.error(502, chosen.refusalCode(), message(request.getTargetAgentId(), chosen));
        }
        return chain.doFilter(request);
    }

    /** The refusal's text: the peer's offers, as {@link com.dvarahq.a2a.core.A2aPeerProtocols} named them. */
    public static String message(String agentId, A2aPeerProtocol chosen) {
        if (A2aPeerProtocol.URL_REFUSED_CODE.equals(chosen.refusalCode())) {
            // The chosen interface's URL failed a check; the registered endpoint is not used in its place.
            return "Upstream agent '" + agentId + "' was not called: " + chosen.refusal()
                    + ". A URL from an Agent Card is followed only when it passes the checks of the registered endpoint.";
        }
        return "Upstream agent '" + agentId + "' offers no A2A interface this gateway can use. It offers: "
                + chosen.refusal() + ". This gateway uses JSON-RPC, at A2A versions it serves.";
    }

    @Override
    public int order() {
        return 412;
    }
}
