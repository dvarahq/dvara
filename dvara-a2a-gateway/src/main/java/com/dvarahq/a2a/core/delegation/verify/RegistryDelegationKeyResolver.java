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

import com.dvarahq.a2a.core.delegation.block.DelegationFormatException;
import com.dvarahq.a2a.core.delegation.block.DelegationIdentifier;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;

import java.util.Objects;
import java.util.Optional;

/**
 * The key resolver over the agent registry (design § 7, § 7.1): the issuer's identifier chooses an agent row in the
 * workspace, and the row's operator-pinned {@code agent_public_key} is the key.
 *
 * <ul>
 *   <li>A registry id matches {@code a2a_agents.agent_id}; a SPIFFE ID or WIMSE URI matches
 *       {@code a2a_agents.workload_identity}. Exact strings, the hop's workspace only.</li>
 *   <li>The key is the pinned key ({@link DelegationKey.Source#PINNED}). A card is {@code VERIFIED} only against that
 *       same key, so source (2) of § 7 is this key too. A key a card carries for itself ({@code SELF_SIGNED}) is never
 *       read: the card JSON is not looked at.</li>
 *   <li>The block's {@code kid} must name the key ({@link DelegationPublicKeys}).</li>
 *   <li>The agent must be {@code ACTIVE}. A suspended or disabled agent issues nothing, the same on a gateway served
 *       from the config bundle (which carries no key for such an agent) and anywhere else.</li>
 * </ul>
 * Anything else resolves to nothing, and the verifier refuses the block {@code unresolved-key}.
 */
public final class RegistryDelegationKeyResolver implements DelegationKeyResolver {

    private final A2aAgentRepository agents;

    public RegistryDelegationKeyResolver(A2aAgentRepository agents) {
        this.agents = Objects.requireNonNull(agents, "agents");
    }

    @Override
    public Optional<DelegationKey> resolve(String kid, String issuer, String workspaceId) {
        if (kid == null || issuer == null || workspaceId == null) {
            return Optional.empty();
        }
        DelegationIdentifier form;
        try {
            form = DelegationIdentifier.of(issuer, "iss");
        } catch (DelegationFormatException e) {
            return Optional.empty();
        }
        Optional<A2aAgent> row = form == DelegationIdentifier.REGISTRY_ID
                ? agents.findByAgentIdAndWorkspaceId(issuer, workspaceId)
                : agents.findByWorkloadIdentityAndWorkspaceId(issuer, workspaceId);
        return row
                .filter(a -> workspaceId.equals(a.getWorkspaceId()))
                .filter(a -> a.getStatus() == A2aAgentStatus.ACTIVE)
                .flatMap(a -> DelegationPublicKeys.parse(a.getAgentPublicKey()))
                .filter(pinned -> pinned.keyId().equals(kid))
                .map(pinned -> new DelegationKey(pinned.key(), DelegationKey.Source.PINNED));
    }
}
