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

import com.dvarahq.a2a.core.delegation.block.DelegationChain;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;

import java.util.List;

/**
 * A chain that passed every check of design § 6 steps 1 to 5: the authority the leaf may use (step 6).
 *
 * <p>Only {@link ChainVerifier} makes one, so holding one means the whole chain verified; nothing partial is ever
 * stamped on a hop. What it does not yet say is whether a given hop is allowed: that is {@link ChainVerifier#requireAudience}
 * (step 7) and {@link #admits} (step 8), both against the hop.
 *
 * @param leafSubject     the leaf's {@code sub}: who acts on this authority
 * @param effectiveGrants the leaf's {@code authorization_details}
 * @param audience        the leaf's {@code aud}: the target agents the chain may be presented to
 * @param chainDigest     {@code BASE64URL(SHA-256(block[0] "\n" … "\n" block[n]))}, for audit only
 * @param depth           the number of blocks
 * @param path            each block's grants, root first: how the authority narrowed
 * @param chain           the verified chain
 */
public record VerifiedDelegation(String leafSubject, List<DelegationGrant> effectiveGrants, List<String> audience,
                                 String chainDigest, int depth, List<List<DelegationGrant>> path,
                                 DelegationChain chain) {

    public VerifiedDelegation {
        effectiveGrants = List.copyOf(effectiveGrants);
        audience = List.copyOf(audience);
        path = path.stream().map(List::copyOf).toList();
    }

    /** The chain's {@code ver}: 2 when every block is bound to the hop's workspace, else 1. */
    public int version() {
        return chain.root().version();
    }

    /**
     * Design § 4, the skill table: true when some leaf grant admits a message hop to {@code targetAgentId}.
     *
     * <ul>
     *   <li>{@code RESOLVED}: the grant's {@code target} matches and its {@code skill} matches {@code skill}.</li>
     *   <li>{@code ABSENT} (or no resolution): the grant's {@code target} matches and its {@code skill} is exactly
     *       {@code *}. A named-skill grant never admits a hop that names no skill.</li>
     *   <li>{@code AMBIGUOUS}: never. There is no safe skill to pick.</li>
     * </ul>
     *
     * <p>A task operation invokes no skill: use {@link #admitsTaskOperation}.
     */
    public boolean admits(String targetAgentId, A2aSkillResolution resolution, String skill) {
        A2aSkillResolution r = resolution == null ? A2aSkillResolution.ABSENT : resolution;
        if (r == A2aSkillResolution.AMBIGUOUS) {
            return false;
        }
        for (DelegationGrant grant : effectiveGrants) {
            if (!DelegationGlobs.matches(grant.target(), targetAgentId)) {
                continue;
            }
            boolean skillAdmitted = r == A2aSkillResolution.RESOLVED && skill != null
                    ? DelegationGlobs.matches(grant.skill(), skill)
                    : "*".equals(grant.skill());
            if (skillAdmitted) {
                return true;
            }
        }
        return false;
    }

    /**
     * Design § 4, {@code NOT_APPLICABLE}: a task operation (get, cancel, resubscribe, push config) invokes no skill, so
     * a grant admits it when its {@code target} matches, whatever its {@code skill}. Whether the task is the caller's
     * own is the hop check's to confirm.
     */
    public boolean admitsTaskOperation(String targetAgentId) {
        return effectiveGrants.stream().anyMatch(g -> DelegationGlobs.matches(g.target(), targetAgentId));
    }
}
