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
package com.dvarahq.a2a.core.chain;

import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.List;
import java.util.Map;

/**
 * Default {@link A2aFilterChain} — walks the ordered {@link A2aFilter} list, one
 * immutable positional chain instance per step (safe for the virtual-thread
 * request model). Mirrors {@code DefaultMcpFilterChain}. If no terminal filter
 * returns a response (empty or exhausted chain), it fails closed with a 500.
 */
public class DefaultA2aFilterChain implements A2aFilterChain {

    private final List<A2aFilter> filters;
    private final int index;

    public DefaultA2aFilterChain(List<A2aFilter> filters) {
        this(filters, 0);
    }

    private DefaultA2aFilterChain(List<A2aFilter> filters, int index) {
        this.filters = filters;
        this.index = index;
    }

    @Override
    public A2aResponse doFilter(A2aRequest request) {
        if (index >= filters.size()) {
            return A2aResponse.builder()
                    .httpStatus(500)
                    .body(Map.of("error", "No terminal filter in chain"))
                    .errorCode("a2a_internal_error")
                    .errorMessage("No terminal filter in chain")
                    .build();
        }
        A2aFilterChain next = new DefaultA2aFilterChain(filters, index + 1);
        return filters.get(index).filter(request, next);
    }
}
