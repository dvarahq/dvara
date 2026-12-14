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

import java.util.Map;

/**
 * How a DELEGATED hop's token reached the peer, as its records show it: the delegation mode, and for an
 * exchange its record (who acted for whom, toward which peer, by fingerprint). Never a token.
 */
public final class A2aDelegationRecord {

    private A2aDelegationRecord() {
    }

    /**
     * How a DELEGATED hop's token reached the peer, on an audit payload: an exchanged token's record (who acted
     * for whom, toward which peer, by fingerprint), {@code delegation_mode=passthrough}, or
     * {@code delegation_mode=gateway_client} with the gateway's client id as {@code actor}. Never a token.
     */
    public static void stamp(Map<String, Object> payload,
                                       com.dvarahq.gateway.core.a2a.A2aRequest request) {
        if (request.getTokenExchange() != null) {
            request.getTokenExchange().putOnAudit(payload);
        } else if (request.getDelegationMode() != null) {
            payload.put("delegation_mode", request.getDelegationMode());
            var agent = request.getResolvedAgent();
            if (A2aUpstreamOAuth.GATEWAY_CLIENT.equals(request.getDelegationMode()) && agent != null
                    && agent.getUpstreamOAuth() != null) {
                // The gateway's own client at the identity provider called the agent, for the API key
                payload.put("actor", agent.getUpstreamOAuth().getClientId());
                if (agent.getUpstreamOAuth().getAudience() != null) {
                    payload.put("audience", agent.getUpstreamOAuth().getAudience());
                }
            }
        }
    }

    /** The same on a hop row: the mode, and the exchanged token's fingerprint, audience and scopes. */
    public static void stamp(com.dvarahq.gateway.core.a2a.A2aHopRecord hop,
                                       com.dvarahq.gateway.core.a2a.A2aRequest request) {
        if (!"DELEGATED".equals(hop.getAuthMode())) {
            return;
        }
        hop.setDelegationMode(request.getDelegationMode());
        var exchange = request.getTokenExchange();
        if (exchange != null) {
            hop.setIssuedTokenFingerprint(exchange.issuedTokenFingerprint());
            hop.setExchangeAudience(exchange.audience());
            hop.setExchangeScopes(exchange.recordedScopes());
        }
    }

}
