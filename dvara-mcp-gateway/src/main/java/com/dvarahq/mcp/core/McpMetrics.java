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
package com.dvarahq.mcp.core;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * The per-tool-call MCP metrics.
 *
 * <p>{@code mcp_tool_calls_total} and {@code mcp_tool_call_latency_seconds} were documented in
 * {@code docs/claude/features.md}, built in {@code GatewayMetrics} — and incremented by nothing.
 * Proven rather than assumed: a live stack with <b>24 rows in {@code mcp_tool_calls}</b> and 54
 * {@code MCP_TOOL_RESULT} audit events exported neither series, and {@code grep recordMcpToolCall}
 * returned two hits, both declarations.</p>
 *
 * <p><b>Why here rather than in {@code GatewayMetrics}.</b> That class lives in
 * the gateway application, and {@code dvara-mcp-gateway} cannot depend upward on the application
 * that assembles it. Emitting from the module that owns the call path is what makes the metric
 * reachable at all — the same reasoning as {@code AgenticMetrics}. The dead recorders in
 * {@code GatewayMetrics} are deleted in this change rather than left to mislead the next reader.</p>
 *
 * <p><b>Tag names are the documented ones</b> and are load-bearing: an operator's dashboard groups
 * by {@code tool_name} and alerts on {@code status}. Changing them silently breaks queries that
 * still run.</p>
 */
public final class McpMetrics {

    private static final Logger log = LoggerFactory.getLogger(McpMetrics.class);

    /** Micrometer rejects a null tag value, and dropping the tag would change the series identity. */
    private static final String UNKNOWN = "unknown";

    private McpMetrics() {
    }

    /**
     * Counts one governed MCP tool call and records its latency.
     *
     * <p>Called from the one place the row, the audit event and the metric all describe the same
     * event, so the three cannot disagree about what happened.</p>
     *
     * @param registry  the meter registry; {@code null} is tolerated — micrometer is optional here,
     *                  and a missing metric must never break the call it is describing
     * @param workspace the calling workspace
     * @param serverId  the registered MCP server
     * @param toolName  the tool invoked
     * @param status    {@code success} or {@code error}
     * @param latencyMs upstream latency; skipped when unknown (a negative or absent value)
     */
    public static void toolCall(MeterRegistry registry, String workspace, String serverId,
                                String toolName, String status, long latencyMs) {
        if (registry == null) {
            return;
        }
        try {
            Counter.builder("mcp_tool_calls_total")
                    .description("Total governed MCP tool calls")
                    .tag("workspace", safe(workspace))
                    .tag("server_id", safe(serverId))
                    .tag("tool_name", safe(toolName))
                    .tag("status", safe(status))
                    .register(registry)
                    .increment();

            // A latency of 0 is a real measurement; a negative one means the filter never saw the
            // upstream call, and recording it would put a fabricated 0 into a percentile.
            if (latencyMs >= 0) {
                Timer.builder("mcp_tool_call_latency_seconds")
                        .description("MCP tool call latency")
                        .tag("server_id", safe(serverId))
                        .tag("tool_name", safe(toolName))
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry)
                        .record(Duration.ofMillis(latencyMs));
            }
        } catch (Exception e) {
            // Best-effort, and swallowed: the same rule the signing audit writer states for its own
            // counters. A metrics failure must never break the tool call it is describing.
            log.warn("Failed to record MCP tool-call metrics: {}", e.getMessage());
        }
    }

    private static String safe(String v) {
        return v != null && !v.isBlank() ? v : UNKNOWN;
    }
}
