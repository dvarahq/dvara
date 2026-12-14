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

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.a2a.core.A2aMessageSize;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

/**
 * A2A filter (order 440) that refuses a message larger than {@code a2a.limits.max-message-length} with
 * {@code 413 A2A_MESSAGE_TOO_LARGE}.
 *
 * <p>It runs after the audit filter (410), so the refusal is audited and recorded as a hop, and before
 * policy (450) and the PII scan (500), so an oversized message is never scanned. The scan's cost grows
 * faster than the message: a 64 KB message took 82 seconds, and a 512 KB one did not finish.</p>
 */
public class A2aMessageSizeFilter implements A2aFilter {

    private final int maxMessageLength;

    public A2aMessageSizeFilter(int maxMessageLength) {
        this.maxMessageLength = maxMessageLength;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        var refusal = A2aMessageSize.refusal(request.getParams(), maxMessageLength);
        if (refusal.isPresent()) {
            return A2aErrors.error(413, A2aMessageSize.CODE, refusal.get());
        }
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 440;
    }
}
