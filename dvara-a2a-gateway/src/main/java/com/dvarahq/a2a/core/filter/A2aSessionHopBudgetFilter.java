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
import com.dvarahq.gateway.core.tier.GovernedCallAdmission;

import java.util.Optional;

/**
 * Order 560: the session's safety hop budget, after the guard (520), the loop check (525) and the monthly hop
 * cap (550), before human approval (600) and the peer (1000).
 *
 * <p>The hop takes one place in its session's budget here, and gives it back when it does not reach its peer after
 * all: approval denied or timed out, a session killed while it waited, any later refusal. So the budget counts only
 * forwarded hops, and a hop refused earlier never gets here. It is a safety limit, not billing: the cap at 550 counts
 * and bills as before, and a refusal here is not billed because the peer is not reached.
 *
 * <p>The hop cap's own count is kept: this filter runs inside the cap's scope, so it passes "reached" on to it.
 */
public class A2aSessionHopBudgetFilter implements A2aFilter {

    private final A2aDelegation delegation;

    public A2aSessionHopBudgetFilter(A2aDelegation delegation) {
        this.delegation = delegation;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<A2aResponse> refused = delegation.reserveHop(request);
        if (refused.isPresent()) {
            return refused.get();
        }
        if (request.getHopBudgetKey() == null) {
            return chain.doFilter(request);   // no budget, or the count could not be read and the hop goes on
        }
        boolean[] reached = new boolean[1];
        try {
            return GovernedCallAdmission.run(() -> chain.doFilter(request), () -> {
                reached[0] = true;
                GovernedCallAdmission.reached();   // the enclosing scope (the cap's) counts it too
            });
        } finally {
            if (!reached[0]) {
                delegation.releaseHop(request);
            }
        }
    }

    @Override
    public int order() {
        return 560;
    }
}
