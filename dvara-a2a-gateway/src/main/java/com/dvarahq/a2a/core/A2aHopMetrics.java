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
package com.dvarahq.a2a.core;

import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * The per-hop A2A metrics and access-log line.
 *
 * <p>The A2A plane had a generic request timer and nothing else: no count of hops by workspace, agent or
 * outcome, which MCP has had and a hop's trace id was on no log line, only inside SIEM-export
 * messages. Called beside each hop row, so the row, the counter and the line describe the same hop.
 *
 * <p>The line goes to the logger {@code com.dvarahq.a2a.hop}, with its fields as key-value pairs (a field
 * each in the JSON log) and in the text. It carries no key, token or message content.
 */
public final class A2aHopMetrics {

    private static final Logger log = LoggerFactory.getLogger(A2aHopMetrics.class);
    private static final Logger hops = LoggerFactory.getLogger("com.dvarahq.a2a.hop");
    private static final String UNKNOWN = "unknown";

    private A2aHopMetrics() {
    }

    /** Counts the hop, times it, and logs it. A null registry skips the metrics, never the line. */
    public static void hop(MeterRegistry registry, A2aHopRecord r) {
        if (r == null) {
            return;
        }
        String outcome = r.isError() ? "error" : "success";
        try {
            var line = hops.atInfo();
            // The request's MDC already carries trace_id on the calling thread, and the JSON encoder writes both:
            // the key appeared twice. Add it only where the MDC does not hold this hop's id (a stream's thread).
            if (!java.util.Objects.equals(org.slf4j.MDC.get("trace_id"), r.getTraceId())) {
                line = line.addKeyValue("trace_id", r.getTraceId());
            }
            line.addKeyValue("session_id", r.getSessionId())
                    .addKeyValue("workspace", r.getWorkspaceId())
                    .addKeyValue("target_agent", r.getTargetAgentId())
                    .addKeyValue("operation", r.getOperation())
                    .addKeyValue("outcome", outcome)
                    .addKeyValue("error_code", r.getErrorCode())
                    .addKeyValue("http_status", r.getHttpStatus())
                    .addKeyValue("latency_ms", r.getLatencyMs())
                    .addKeyValue("peer_a2a_version", r.getPeerA2aVersion())
                    .addKeyValue("peer_a2a_binding", r.getPeerA2aBinding())
                    .log("A2A hop {} to {} in {}: {}{} ({} ms) trace_id={} session_id={}", r.getOperation(),
                            r.getTargetAgentId(), r.getWorkspaceId(), outcome,
                            r.getErrorCode() != null ? " " + r.getErrorCode() : "", r.getLatencyMs(),
                            r.getTraceId(), r.getSessionId());
        } catch (RuntimeException e) {
            log.warn("Failed to log an A2A hop: {}", e.getClass().getSimpleName());
        }
        if (registry == null) {
            return;
        }
        try {
            Counter.builder("a2a_hops_total")
                    .description("Governed A2A hops")
                    .tag("workspace", safe(r.getWorkspaceId()))
                    .tag("target_agent", safe(r.getTargetAgentId()))
                    .tag("operation", safe(r.getOperation()))
                    .tag("outcome", outcome)
                    .tag("error_code", r.getErrorCode() != null ? r.getErrorCode() : "none")
                    // What the hop spoke to its peer. Both come from closed sets (the served versions and
                    // the bindings the gateway implements), so they add at most a few series; "none" when refused.
                    .tag("peer_version", r.getPeerA2aVersion() != null ? r.getPeerA2aVersion() : "none")
                    .tag("peer_binding", r.getPeerA2aBinding() != null ? r.getPeerA2aBinding() : "none")
                    .register(registry)
                    .increment();
            // A refused hop never reached the peer: its time is the gateway's, and belongs in no peer percentile.
            if (r.getHttpStatus() > 0) {
                Timer.builder("a2a_hop_latency_seconds")
                        .description("A2A hop latency, open to last byte")
                        .tag("target_agent", safe(r.getTargetAgentId()))
                        .tag("operation", safe(r.getOperation()))
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry)
                        .record(Duration.ofMillis(Math.max(0, r.getLatencyMs())));
            }
        } catch (RuntimeException e) {
            // A metrics failure must never break the hop it describes (the McpMetrics rule).
            log.warn("Failed to record A2A hop metrics: {}", e.getClass().getSimpleName());
        }
    }

    private static String safe(String v) {
        return v != null && !v.isBlank() ? v : UNKNOWN;
    }
}
