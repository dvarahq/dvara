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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A2A filter (order 420) that refuses a hop on a killed session before anything counts or parks it.
 *
 * <p>The kill check used to run only in {@link A2aSessionRecordingFilter} at 900, after the hop cap (550) and the
 * approval gate (600). A hop on a killed session was counted against the workspace's band and sent to reviewers,
 * and waited up to the approval timeout before it was refused. This runs after auth (100), which sets the
 * workspace, and inside audit (410), so the refusal is still recorded. The recording filter keeps its own check.
 */
public class A2aSessionKillFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aSessionKillFilter.class);

    private final A2aSessionTracker sessionTracker;
    /** Kills made on any plane; null only where no index is registered. */
    private final com.dvarahq.gateway.core.session.SessionKillIndex killIndex;
    /** Records the first refusal per session on this plane; null where none is registered. */
    private final com.dvarahq.gateway.core.session.SessionKillEnforcement enforcement;

    public A2aSessionKillFilter(A2aSessionTracker sessionTracker) {
        this(sessionTracker, null);
    }

    public A2aSessionKillFilter(A2aSessionTracker sessionTracker,
                                com.dvarahq.gateway.core.session.SessionKillIndex killIndex) {
        this(sessionTracker, killIndex, null);
    }

    public A2aSessionKillFilter(A2aSessionTracker sessionTracker,
                                com.dvarahq.gateway.core.session.SessionKillIndex killIndex,
                                com.dvarahq.gateway.core.session.SessionKillEnforcement enforcement) {
        this.sessionTracker = sessionTracker;
        this.killIndex = killIndex;
        this.enforcement = enforcement;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        String sessionId = request.getSessionId();
        if (sessionId != null && isKilled(request.getWorkspaceId(), sessionId)) {
            log.info("Blocked hop for killed A2A session: {}", sessionId);
            throw new GatewayException("A2A_SESSION_KILLED", "A2A session has been killed: " + sessionId);
        }
        return chain.doFilter(request);
    }

    /**
     * This plane's own kills, or a kill made on any plane: the session is one session on the LLM, MCP and
     * A2A planes, so a kill made on one stops the others.
     */
    private boolean isKilled(String workspaceId, String sessionId) {
        var kill = killIndex == null ? java.util.Optional.<com.dvarahq.gateway.core.session.SessionKillIndex.Kill>empty()
                : killIndex.find(workspaceId, sessionId);
        if (kill.isEmpty() && !sessionTracker.isKilled(workspaceId, sessionId)) {
            return false;
        }
        if (enforcement != null) {
            enforcement.enforced(com.dvarahq.gateway.core.session.SessionKillEnforcement.Plane.A2A,
                    workspaceId, sessionId, kill.orElse(null));
        }
        return true;
    }

    @Override
    public int order() {
        return 420;
    }
}
