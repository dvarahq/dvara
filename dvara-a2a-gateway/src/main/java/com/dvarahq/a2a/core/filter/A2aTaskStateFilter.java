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

import com.dvarahq.a2a.core.tasks.A2aTaskLifecycle;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Optional;

/**
 * A2A filter (order 950) that holds a {@code message:send} hop to the task lifecycle: a message into
 * a task the gateway saw finish is refused before the peer, and the peer's answer is observed on the way
 * back, so a post-terminal update or an {@code AUTH_REQUIRED} the workspace denies replaces it.
 *
 * <p>Just inside session recording (900) and just outside the upstream connector (1000), so every filter
 * that records the hop sees the answer the caller will get.
 */
public class A2aTaskStateFilter implements A2aFilter {

    private final A2aTaskLifecycle lifecycle;

    public A2aTaskStateFilter(A2aTaskLifecycle lifecycle) {
        this.lifecycle = lifecycle;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<A2aResponse> refused = lifecycle.refuseMessageToTerminalTask(request);
        if (refused.isPresent()) {
            return refused.get();
        }
        return lifecycle.inspect(request, chain.doFilter(request));
    }

    @Override
    public int order() {
        return 950;
    }
}
