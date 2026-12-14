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

import com.dvarahq.a2a.core.extension.A2aExtensionGovernor;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Optional;

/**
 * Order 413: the hop's A2A extensions. Decides which are active, refuses a peer
 * that requires one that is not, and removes extension URIs that are not active from the message sent and from the
 * peer's answer.
 *
 * <p>After the peer-protocol filter (412), since both read the peer's card and a peer that cannot be called needs no
 * extension check; after the audit filter (410), so a refusal is a hop with its row and its audit event; before
 * policy, the PII scan and approval, which then see the message as it will be sent.</p>
 */
public class A2aExtensionFilter implements A2aFilter {

    private final A2aExtensionGovernor governor;

    public A2aExtensionFilter(A2aExtensionGovernor governor) {
        this.governor = governor;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<A2aResponse> refused = governor.negotiate(request);
        if (refused.isPresent()) {
            return refused.get();
        }
        A2aResponse response = chain.doFilter(request);
        if (response != null && response.getHttpStatus() < 400) {
            governor.stripAnswer(request, response.getBody());
        }
        return response;
    }

    @Override
    public int order() {
        return 413;
    }
}
