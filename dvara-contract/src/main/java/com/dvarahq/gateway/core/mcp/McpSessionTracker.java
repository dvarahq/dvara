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
package com.dvarahq.gateway.core.mcp;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Tracks MCP agent sessions for chain tracing and governance.
 */
public interface McpSessionTracker {

    void recordCall(McpRequest request, McpResponse response);

    /**
     * A session in one workspace. Session ids are chosen by the client, so the same id can name a
     * different session in each workspace; every lookup, kill and kill check takes both.
     */
    Optional<McpSession> getSession(String workspaceId, String sessionId);

    /**
     * Every workspace's session under this id, for the platform Console, which is reached by id. The
     * default composes {@link #getAllSessions()}; the JDBC tracker queries by id.
     */
    default List<McpSession> findSessions(String sessionId) {
        return getAllSessions().stream()
                .filter(s -> sessionId != null && sessionId.equals(s.getSessionId()))
                .toList();
    }

    List<McpSession> getActiveSessions();

    List<McpSession> getAllSessions();

    List<McpSession> getSessionsByWorkspaceId(String workspaceId);

    void killSession(String workspaceId, String sessionId);

    boolean isKilled(String workspaceId, String sessionId);

    /**
     * A bounded, newest-first page of sessions. {@code workspaceId} null/blank spans all
     * workspaces; {@code activeOnly == TRUE} restricts to sessions that have not been killed.
     * Pushes limit + offset to the store so the session console never loads an unbounded
     * (or hard-capped-at-500) aggregate. Default composes the existing accessors and slices
     * in memory; the JDBC tracker overrides with SQL {@code LIMIT/OFFSET} over the
     * {@code GROUP BY session_id} aggregate.
     */
    default List<McpSession> findPage(String workspaceId, Boolean activeOnly, int limit, int offset) {
        List<McpSession> matched = matching(workspaceId, activeOnly);
        int start = Math.min(Math.max(0, offset), matched.size());
        int end = Math.min(start + Math.max(0, limit), matched.size());
        return matched.subList(start, end);
    }

    /** Total sessions matching the same filters as {@link #findPage} (for the page count). */
    default long countMatching(String workspaceId, Boolean activeOnly) {
        return matching(workspaceId, activeOnly).size();
    }

    /**
     * The sessions with the most tool calls, most first; a tie goes to the session seen most recently.
     * {@code workspaceId} null/blank spans all workspaces. The analytics leaderboard reads this. The default
     * composes the existing accessors; the JDBC tracker ranks and limits in SQL over every session.
     */
    default List<McpSession> findTopByToolCalls(String workspaceId, int limit) {
        return matching(workspaceId, null).stream()
                .sorted(Comparator.comparingInt(McpSession::getToolCallCount).reversed()
                        .thenComparing(McpSession::getLastSeen, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(Math.max(0, limit))
                .toList();
    }

    /**
     * Session totals for the analytics page: every session, the ones not killed, and the ones with at least
     * one failed tool call. {@code workspaceId} null/blank spans all workspaces. The default composes the existing
     * accessors; the JDBC tracker counts in SQL over every session.
     */
    default McpSessionCounts countOutcomes(String workspaceId) {
        List<McpSession> sessions = matching(workspaceId, null);
        return new McpSessionCounts(sessions.size(),
                sessions.stream().filter(McpSession::isActive).count(),
                sessions.stream().filter(s -> s.getErrorCount() > 0).count());
    }

    private List<McpSession> matching(String workspaceId, Boolean activeOnly) {
        List<McpSession> base = (workspaceId != null && !workspaceId.isBlank())
                ? getSessionsByWorkspaceId(workspaceId)
                : getAllSessions();
        if (Boolean.TRUE.equals(activeOnly)) {
            return base.stream().filter(McpSession::isActive).toList();
        }
        return base;
    }
}