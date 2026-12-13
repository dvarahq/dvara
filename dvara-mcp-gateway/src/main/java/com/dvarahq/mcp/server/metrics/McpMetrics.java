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
package com.dvarahq.mcp.server.metrics;

import com.dvarahq.gateway.core.mcp.McpApprovalMetricsListener;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class McpMetrics implements McpApprovalMetricsListener {

    private final MeterRegistry registry;

    public McpMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * Counts one request. {@code errorCode} is the lower-case code the refusal's body carries, or {@code null} for a
     * request that was not refused, counted as {@code error_code="none"}, as {@code a2a_requests_total} does.
     */
    public void recordRequest(String workspace, String serverId, String operation, String status,
                              String errorCode, Duration latency) {
        Counter.builder("mcp_requests_total")
                .tag("workspace", safe(workspace))
                .tag("server_id", safe(serverId))
                .tag("operation", safe(operation))
                .tag("status", safe(status))
                .tag("error_code", errorCode != null ? errorCode : "none")
                .register(registry).increment();

        Timer.builder("mcp_latency_seconds")
                .tag("workspace", safe(workspace))
                .tag("server_id", safe(serverId))
                .tag("operation", safe(operation))
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry).record(latency);
    }

    public void recordError(String serverId, String errorCode) {
        Counter.builder("mcp_errors_total")
                .tag("server_id", safe(serverId))
                .tag("error_code", safe(errorCode))
                .register(registry).increment();
    }

    @Override
    public void onApprovalRequested(String workspace, String serverId, String toolName) {
        Counter.builder("mcp_approval_requests_total")
                .tag("workspace", safe(workspace))
                .tag("server_id", safe(serverId))
                .tag("tool_name", safe(toolName))
                .register(registry).increment();
    }

    @Override
    public void onApprovalGranted(String workspace) {
        Counter.builder("mcp_approval_granted_total")
                .tag("workspace", safe(workspace))
                .register(registry).increment();
    }

    @Override
    public void onApprovalDenied(String workspace) {
        Counter.builder("mcp_approval_denied_total")
                .tag("workspace", safe(workspace))
                .register(registry).increment();
    }

    @Override
    public void onApprovalTimeout(String workspace) {
        Counter.builder("mcp_approval_timeout_total")
                .tag("workspace", safe(workspace))
                .register(registry).increment();
    }

    private static String safe(String value) {
        return value != null ? value : "unknown";
    }
}
