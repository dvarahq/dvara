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
package com.dvarahq.mcp.core.chain;

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultMcpFilterChainTest {

    @Test
    void executesFiltersInOrder() {
        List<String> order = new ArrayList<>();

        McpFilter first = (req, chain) -> {
            order.add("first");
            return chain.doFilter(req);
        };
        McpFilter second = (req, chain) -> {
            order.add("second");
            return McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
        };

        DefaultMcpFilterChain chain = new DefaultMcpFilterChain(List.of(first, second));
        McpResponse response = chain.doFilter(McpRequest.builder().build());

        assertThat(order).containsExactly("first", "second");
        assertThat(response.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void terminalFilterReached() {
        McpFilter terminal = (req, chain) ->
                McpResponse.builder().httpStatus(200).body(Map.of("terminal", true)).build();

        DefaultMcpFilterChain chain = new DefaultMcpFilterChain(List.of(terminal));
        McpResponse response = chain.doFilter(McpRequest.builder().build());

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("terminal", true);
    }

    @Test
    void emptyChainReturnsError() {
        DefaultMcpFilterChain chain = new DefaultMcpFilterChain(List.of());
        McpResponse response = chain.doFilter(McpRequest.builder().build());

        assertThat(response.getHttpStatus()).isEqualTo(500);
        assertThat(response.getErrorCode()).isEqualTo("mcp_internal_error");
    }

    @Test
    void exceptionPropagates() {
        McpFilter throwing = (req, chain) -> {
            throw new RuntimeException("test error");
        };

        DefaultMcpFilterChain chain = new DefaultMcpFilterChain(List.of(throwing));

        try {
            chain.doFilter(McpRequest.builder().build());
            assertThat(true).as("Expected exception to propagate").isFalse();
        } catch (RuntimeException e) {
            assertThat(e.getMessage()).isEqualTo("test error");
        }
    }
}
