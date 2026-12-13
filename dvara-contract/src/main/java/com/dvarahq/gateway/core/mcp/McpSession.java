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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Set;

/**
 * Tracks an MCP agent session's lifecycle and aggregated metrics.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class McpSession {
    private String sessionId;
    private String workspaceId;
    private Instant firstSeen;
    private Instant lastSeen;
    private int toolCallCount;
    private int errorCount;
    private long totalLatencyMs;
    private Set<String> distinctServers;
    private Set<String> distinctTools;
    private boolean active;
}