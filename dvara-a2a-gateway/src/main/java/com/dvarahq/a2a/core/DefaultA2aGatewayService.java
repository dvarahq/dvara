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
package com.dvarahq.a2a.core;

import com.dvarahq.a2a.core.chain.DefaultA2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aGatewayService;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Licensed {@link A2aGatewayService}: governs a single A2A hop by running the ordered
 * {@link A2aFilter} chain. Mirrors {@code DefaultMcpGatewayService} — filters are
 * sorted once by {@link A2aFilter#order()} at construction, and a fresh
 * {@link DefaultA2aFilterChain} is built per request.
 *
 * <p>Filters (policy, PII, approval, loop, and the terminal upstream connector) are
 * contributed as beans by {@code A2aGatewayAutoConfiguration}.</p>
 */
public class DefaultA2aGatewayService implements A2aGatewayService {

    private final List<A2aFilter> filters;

    public DefaultA2aGatewayService(List<A2aFilter> filters) {
        this.filters = new ArrayList<>(filters);
        this.filters.sort(Comparator.comparingInt(A2aFilter::order));
    }

    @Override
    public A2aResponse execute(A2aRequest request) {
        DefaultA2aFilterChain chain = new DefaultA2aFilterChain(filters);
        return chain.doFilter(request);
    }
}
