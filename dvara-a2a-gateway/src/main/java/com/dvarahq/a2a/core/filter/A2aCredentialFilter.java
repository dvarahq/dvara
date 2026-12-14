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

import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Optional;

/**
 * Order 437: the token a hop gets from a token endpoint (the caller's exchanged, or an OAuth agent's), after
 * the caller check (435), so a caller who may not use the agent, or whose user token is refused, causes no call to a
 * token endpoint. The registry filter (400) reads the stored credential, client certificate and SigV4 signer.
 */
public class A2aCredentialFilter implements A2aFilter {

    private final A2aRegistryFilter registry;

    public A2aCredentialFilter(A2aRegistryFilter registry) {
        this.registry = registry;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<A2aResponse> refused = registry.upstreamCredentials(request);
        return refused.isPresent() ? refused.get() : chain.doFilter(request);
    }

    @Override
    public int order() {
        return 437;
    }
}
