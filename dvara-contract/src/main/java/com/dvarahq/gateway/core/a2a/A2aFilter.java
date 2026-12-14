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
package com.dvarahq.gateway.core.a2a;

/**
 * One stage in the A2A governance filter chain for a single hop. Mirrors
 * {@code McpFilter} on the MCP plane; filters are ordered by {@link #order()} and
 * invoked in sequence, each deciding whether to short-circuit (return a response)
 * or delegate to the rest of the chain. The terminal filter forwards to the peer
 * agent (the upstream connector, another change).
 */
public interface A2aFilter {

    A2aResponse filter(A2aRequest request, A2aFilterChain chain);

    default int order() {
        return 0;
    }
}