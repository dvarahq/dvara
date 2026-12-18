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
package com.dvarahq.gateway.agentic.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The two agentic-governance counters, defined in one place.
 *
 * <p>Both were documented — in {@code docs/claude/features.md} and on the public observability page
 * — and emitted by nothing at all. The cost of that is specific and worse than an absent metric: an
 * operator builds an alert on "an agent loop was detected", the rule never fires, and <b>silence
 * reads as safety</b>. It is a control someone believes they have, on the plane where a runaway
 * agent is the failure mode.</p>
 *
 * <p><b>Why a shared class rather than an increment at each site.</b> A session kill is raised from
 * three places — the auto-kill after a detected loop (in this repository, {@code McpTaskFilter}), the control plane,
 * and the workspace pages — and
 * a metric name copied into three files is a name that drifts in two of them. The whole defect this
 * fixes is a symbol that exists in the docs and nowhere else; three literals would be the same
 * failure waiting to happen.</p>
 *
 * <p><b>Why the kill counter is not on {@code McpSessionTracker.killSession}</b>, which looks like
 * the obvious single choke point: its signature is {@code killSession(String sessionId)} and carries
 * no workspace, so it cannot produce the documented label; recovering one is impossible on a
 * decoupled pod, where the deny-list session tracker's {@code getSession} throws by design; and there are
 * two implementations, so "one place" was always two. The three call sites all hold a workspace
 * already. The deny-list tracker, which is not in this repository, is deliberately <b>not</b>
 * instrumented — a kill there
 * is explicitly not a kill (it warns that nothing was persisted and that a fleet-wide kill must come
 * from the control plane), so counting it would report kills that did not happen.</p>
 */
public final class AgenticMetrics {

    private static final Logger log = LoggerFactory.getLogger(AgenticMetrics.class);

    /** Tag value for an absent label — Micrometer rejects null, and dropping the tag would change the series. */
    private static final String UNKNOWN = "unknown";

    private AgenticMetrics() {
    }

    /**
     * Counts one detected agent loop.
     *
     * @param registry  the meter registry; {@code null} is tolerated (micrometer is an optional
     *                  dependency of this module)
     * @param workspace the workspace whose agent looped
     * @param loopType  {@code REPETITION} / {@code CYCLE} / {@code RATE}
     */
    public static void loopDetected(MeterRegistry registry, String workspace, String loopType) {
        record(registry, () -> Counter.builder("mcp_agent_loop_detected_total")
                .description("Total agent loops detected on the MCP plane")
                .tag("workspace", safe(workspace))
                .tag("loop_type", safe(loopType))
                .register(registry)
                .increment());
    }

    /**
     * Counts one agent session killed — by the auto-kill, the control plane, or the workspace pages.
     *
     * @param registry  the meter registry; {@code null} is tolerated
     * @param workspace the workspace the killed session belonged to
     */
    public static void sessionKilled(MeterRegistry registry, String workspace) {
        record(registry, () -> Counter.builder("mcp_agent_sessions_killed_total")
                .description("Total agent sessions killed on the MCP plane")
                .tag("workspace", safe(workspace))
                .register(registry)
                .increment());
    }

    /**
     * Best-effort and swallowed — the same rule {@code the signing audit writer} states for its own
     * counters: a metrics failure must never break the governance action it is describing. Killing
     * a runaway session is the point; counting it is not.
     */
    private static void record(MeterRegistry registry, Runnable increment) {
        if (registry == null) {
            return;
        }
        try {
            increment.run();
        } catch (Exception e) {
            log.warn("Failed to record agentic metric: {}", e.getMessage());
        }
    }

    private static String safe(String value) {
        return value != null && !value.isBlank() ? value : UNKNOWN;
    }
}
