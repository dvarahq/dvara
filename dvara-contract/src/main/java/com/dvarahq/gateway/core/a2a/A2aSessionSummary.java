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

import java.time.Instant;

/**
 * A derived A2A session — one distinct {@code session_id} in {@code a2a_hops}, with its
 * per-session aggregates. There is no durable A2A session store (the in-process
 * {@code A2aSessionTracker} is per-pod), so the control plane derives sessions by grouping the
 * hop-metering table, the same way {@code JdbcMcpSessionTracker} derives MCP sessions from
 * {@code mcp_tool_calls}. Read-only: no kill / active state (that would need cross-pod
 * proxy enforcement).
 *
 * @param sessionId       the A2A session id (never null — null-session hops are excluded)
 * @param workspaceId        owning workspace
 * @param hopCount        number of governed hops in the session
 * @param errorCount      hops that errored
 * @param totalLatencyMs  summed hop latency
 * @param distinctSkills  distinct skills invoked in the session
 * @param firstSeen       earliest hop timestamp
 * @param lastSeen        latest hop timestamp
 */
public record A2aSessionSummary(String sessionId, String workspaceId, long hopCount, long errorCount,
                                long totalLatencyMs, long distinctSkills,
                                Instant firstSeen, Instant lastSeen) {
}