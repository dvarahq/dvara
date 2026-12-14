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

import com.dvarahq.a2a.core.governance.A2aCallerAccess;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Optional;

/**
 * Order 435: after the verified delegation chain (430), so the calling agent is known, and before policy
 * (450), so policy sees {@code auth.sub} and {@code auth.groups}. Refuses a caller not on the target agent's allowed
 * users ({@link A2aCallerAccess}). The stream and task doorways call the same check.
 */
public class A2aCallerAccessFilter implements A2aFilter {

    private final A2aCallerAccess access;

    public A2aCallerAccessFilter(A2aCallerAccess access) {
        this.access = access;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<A2aResponse> refused = access.admit(request, request.getResolvedAgent());
        return refused.isPresent() ? refused.get() : chain.doFilter(request);
    }

    @Override
    public int order() {
        return 435;
    }
}
