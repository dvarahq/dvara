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

import java.util.List;
import java.util.Optional;

/**
 * Tracks A2A sessions for chain tracing and governance (loop detection input,
 * kill switch, hop timeline). A2A-native analogue of {@code McpSessionTracker};
 * records one entry per hop.
 *
 * <p>Default: no-op tracker. The A2A plane registers {@code DefaultA2aSessionTracker}, which keeps
 * sessions in memory on each pod. Where a datasource exists it also saves each kill through
 * {@link A2aSessionKillStore}, so every gateway pod and a restarted one refuse a killed session; hop
 * counts and timelines stay per pod. A pod with no datasource enforces only the kills it made itself.</p>
 */
public interface A2aSessionTracker {

    void recordHop(A2aRequest request, A2aResponse response);

    /** A session in one workspace: session ids are the client's choice, so they are unique only there. */
    Optional<A2aSession> getSession(String workspaceId, String sessionId);

    List<A2aSession> getActiveSessions();

    List<A2aSession> getAllSessions();

    List<A2aSession> getSessionsByWorkspaceId(String workspaceId);

    void killSession(String workspaceId, String sessionId);

    boolean isKilled(String workspaceId, String sessionId);
}