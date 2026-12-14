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
 * Order 415: verifies the delegation chain a hop arrived with, and refuses a chain that is changed, expired,
 * from another workspace or session, or signed with another key, with {@code 403 A2A_DELEGATION_CHAIN_INVALID}.
 *
 * <p>After the audit filter (410), so a refusal is recorded as a denied hop with its row, and before the session kill
 * (420), policy (450) and PII (500), so the verified chain is known to everything that decides on the hop.
 */
public class A2aDelegationChainFilter implements A2aFilter {

    private final A2aDelegation delegation;

    public A2aDelegationChainFilter(A2aDelegation delegation) {
        this.delegation = delegation;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        return delegation.admit(request).orElseGet(() -> chain.doFilter(request));
    }

    @Override
    public int order() {
        return 415;
    }
}
