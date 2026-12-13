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

/**
 * Calls to one tool on one MCP server, aggregated: what the Console analytics heatmap shows.
 *
 * @param serverId     the server the calls went to
 * @param toolName     the tool that was called
 * @param totalCalls   how many calls
 * @param errorCount   how many of them failed
 * @param avgLatencyMs their mean latency, 0 when there were none
 */
public record McpToolCallSummary(String serverId, String toolName, long totalCalls, long errorCount,
                                 double avgLatencyMs) {
}
