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
package com.dvarahq.gateway.core.defaults;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpSession;
import com.dvarahq.gateway.core.mcp.McpSessionTracker;

import java.util.List;
import java.util.Optional;

/**
 * The session tracker for a build with nowhere to track sessions: records nothing, kills nothing,
 * reports every session as alive.
 */
public final class NoOpMcpSessionTracker implements McpSessionTracker {

    @Override
    public void recordCall(McpRequest request, McpResponse response) {
    }

    @Override
    public Optional<McpSession> getSession(String workspaceId, String sessionId) {
        return Optional.empty();
    }

    @Override
    public List<McpSession> getActiveSessions() {
        return List.of();
    }

    @Override
    public List<McpSession> getAllSessions() {
        return List.of();
    }

    @Override
    public List<McpSession> getSessionsByWorkspaceId(String workspaceId) {
        return List.of();
    }

    @Override
    public void killSession(String workspaceId, String sessionId) {
    }

    @Override
    public boolean isKilled(String workspaceId, String sessionId) {
        return false;
    }
}
