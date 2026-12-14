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
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultA2aFilterChainTest {

    private final A2aRequest request = A2aRequest.builder()
            .workspaceId("t1").sourceAgentId("a").targetAgentId("b").skill("s").build();

    @Test
    void emptyChain_failsClosedWith500() {
        A2aResponse response = new DefaultA2aFilterChain(List.of()).doFilter(request);
        assertThat(response.getHttpStatus()).isEqualTo(500);
        assertThat(response.getErrorCode()).isEqualTo("a2a_internal_error");
    }

    @Test
    void filtersInvokedInDeclaredOrder_terminalResponseReturned() {
        List<String> trace = new ArrayList<>();
        A2aFilter first = (req, chain) -> { trace.add("first"); return chain.doFilter(req); };
        A2aFilter terminal = (req, chain) -> {
            trace.add("terminal");
            return A2aResponse.builder().httpStatus(200).build();
        };

        A2aResponse response = new DefaultA2aFilterChain(List.of(first, terminal)).doFilter(request);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(trace).containsExactly("first", "terminal");
    }

    @Test
    void filterCanShortCircuit_withoutCallingRest() {
        List<String> trace = new ArrayList<>();
        A2aFilter blocker = (req, chain) -> {
            trace.add("blocker");
            return A2aResponse.builder().httpStatus(403).errorCode("a2a_denied").build();
        };
        A2aFilter neverReached = (req, chain) -> { trace.add("neverReached"); return chain.doFilter(req); };

        A2aResponse response = new DefaultA2aFilterChain(List.of(blocker, neverReached)).doFilter(request);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(trace).containsExactly("blocker");
    }
}
