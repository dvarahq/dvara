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
package com.dvarahq.gateway.core.a2a;

import java.util.Map;

/**
 * Governed Agent Card discovery for the A2A plane: resolves a registered peer agent,
 * fetches/caches its {@code /.well-known/agent-card.json}, and returns the card with its skills
 * filtered by the workspace's per-agent allow-list. The A2A analogue of MCP tool-sync + a governed
 * passthrough.
 *
 * <p>Default (unlicensed): NoOp throwing {@code GatewayException("A2A_NOT_AVAILABLE", ...)}.
 * Licensed override: {@code DefaultA2aDiscoveryService} in {@code dvara-a2a-gateway}
 * ({@code @Primary}, when a licence is present). Mirrors {@link A2aGatewayService}.</p>
 */
public interface A2aDiscoveryService {

    /**
     * @param agentId      the DVARA agent slug from the discovery path
     * @param rawApiKey    the caller's DVARA API key (authenticated → workspace → allow-list)
     * @param forceRefresh {@code true} to re-fetch the peer card ignoring the TTL (the
     *                     {@code ?refresh=true} query param)
     * @return the peer's Agent Card as a JSON map, with skills filtered per the workspace allow-list
     */
    Map<String, Object> discoverCard(String agentId, String rawApiKey, boolean forceRefresh);

    /**
     * As above, with the caller's on-behalf-of token for a DELEGATED agent, which is the credential an
     * authenticated extended Agent Card is fetched with. The default ignores it.
     *
     * @param delegatedToken the caller's {@code X-Dvara-Delegated-Authorization} token, or null
     */
    default Map<String, Object> discoverCard(String agentId, String rawApiKey, boolean forceRefresh,
                                             String delegatedToken) {
        return discoverCard(agentId, rawApiKey, forceRefresh);
    }
}