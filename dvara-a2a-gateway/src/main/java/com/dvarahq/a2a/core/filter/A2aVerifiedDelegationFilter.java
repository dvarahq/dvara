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

import com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

/**
 * Order 430: verifies the caller's verifiable delegation chain ({@code X-Dvara-Delegated-Authorization:
 * DvaraDeleg …}) and stamps the authority it gives on the hop. See {@link A2aVerifiedDelegationCheck}.
 *
 * <p>The design names this filter {@code A2aDelegationFilter} at 420; both were taken before it was built (the
 * gateway's own delegation guard is {@code A2aDelegationFilter} at 520, the session kill is at 420). 430 is after the
 * registry (400), the audit (410, so a refusal is recorded as a denied hop), the gateway's own chain (415, which
 * reads the key's agent binding) and the session kill (420), and before the size check (440) and policy (450), so
 * policy only ever sees a hop the verified grants admit.
 */
public class A2aVerifiedDelegationFilter implements A2aFilter {

    private final A2aVerifiedDelegationCheck check;

    public A2aVerifiedDelegationFilter(A2aVerifiedDelegationCheck check) {
        this.check = check;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        return check.admit(request).orElseGet(() -> chain.doFilter(request));
    }

    @Override
    public int order() {
        return 430;
    }
}
