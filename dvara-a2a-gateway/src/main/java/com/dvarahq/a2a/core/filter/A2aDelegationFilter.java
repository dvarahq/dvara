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

import com.dvarahq.a2a.core.delegation.A2aDelegation;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

/**
 * Order 520, just before the session loop filter (525): the delegation guard, which refuses a cycle, a chain
 * past the workspace's max-depth, or an agent's hop with no chain where one is required; then appends this hop to its
 * delegation chain, signs it, and sets it for the connector to forward to the peer. A refusal here comes
 * before the hop cap (550) counts it and before the connector reaches the peer, so it is never billed.
 */
public class A2aDelegationFilter implements A2aFilter {

    private final A2aDelegation delegation;

    public A2aDelegationFilter(A2aDelegation delegation) {
        this.delegation = delegation;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        // The guard, before the hop is appended, counted (cap, 550) or forwarded (1000).
        java.util.Optional<A2aResponse> refused = delegation.guard(request);
        if (refused.isPresent()) {
            return refused.get();
        }
        delegation.forward(request);
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 520;
    }
}
