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

import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.core.exception.GatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A2A filter (order 900) that enforces the session kill-switch and records each hop into
 * the session tracker (after the connector returns). Mirrors the MCP plane's session recording filter, which is in
 * the session recording add-on, mcp-gateway-recording, and not in this repository.
 */
public class A2aSessionRecordingFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aSessionRecordingFilter.class);

    private final A2aSessionTracker sessionTracker;

    public A2aSessionRecordingFilter(A2aSessionTracker sessionTracker) {
        this.sessionTracker = sessionTracker;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        String sessionId = request.getSessionId();
        if (sessionId != null && sessionTracker.isKilled(request.getWorkspaceId(), sessionId)) {
            log.info("Blocked hop for killed A2A session: {}", sessionId);
            throw new GatewayException("A2A_SESSION_KILLED", "A2A session has been killed: " + sessionId);
        }

        A2aResponse response = chain.doFilter(request);

        try {
            sessionTracker.recordHop(request, response);
        } catch (Exception e) {
            log.warn("Failed to record A2A hop: {}", e.getMessage());
        }
        return response;
    }

    @Override
    public int order() {
        return 900;
    }
}
