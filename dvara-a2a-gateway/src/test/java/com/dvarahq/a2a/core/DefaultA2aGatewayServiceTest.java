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

import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultA2aGatewayServiceTest {

    private final A2aRequest request = A2aRequest.builder()
            .workspaceId("t1").sourceAgentId("a").targetAgentId("b").skill("s").build();

    /** A pass-through filter that records its label, ordered by {@code order}. */
    private static A2aFilter tracing(String label, int order, List<String> trace) {
        return new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest req, com.dvarahq.gateway.core.a2a.A2aFilterChain chain) {
                trace.add(label);
                return chain.doFilter(req);
            }

            @Override
            public int order() {
                return order;
            }
        };
    }

    @Test
    void filtersExecuteInOrderRegardlessOfRegistrationSequence() {
        List<String> trace = new ArrayList<>();
        // Registered out of order (Spring bean discovery order is not guaranteed).
        List<A2aFilter> filters = List.of(
                tracing("third", 300, trace),
                tracing("first", 100, trace),
                tracing("terminal", 900, trace),
                tracing("second", 200, trace));

        new DefaultA2aGatewayService(filters).execute(request);

        assertThat(trace).containsExactly("first", "second", "third", "terminal");
    }

    @Test
    void emptyFilterList_failsClosedWith500() {
        A2aResponse response = new DefaultA2aGatewayService(List.of()).execute(request);
        assertThat(response.getHttpStatus()).isEqualTo(500);
    }
}
