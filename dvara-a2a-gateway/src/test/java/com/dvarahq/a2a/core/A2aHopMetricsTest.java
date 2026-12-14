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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** A2A had no hop counter by workspace, agent or outcome. */
class A2aHopMetricsTest {

    @Test
    void countsEachHopByWorkspaceAgentAndOutcome() {
        var registry = new SimpleMeterRegistry();

        A2aHopMetrics.hop(registry, hop("t1", "billing", false, null, 200, 40));
        A2aHopMetrics.hop(registry, hop("t1", "billing", false, null, 200, 60));
        A2aHopMetrics.hop(registry, hop("t1", "billing", true, "A2A_UPSTREAM_UNREACHABLE", 502, 10));

        assertThat(registry.get("a2a_hops_total").tag("workspace", "t1").tag("target_agent", "billing")
                .tag("outcome", "success").counter().count()).isEqualTo(2.0);
        assertThat(registry.get("a2a_hops_total").tag("outcome", "error")
                .tag("error_code", "A2A_UPSTREAM_UNREACHABLE").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("a2a_hop_latency_seconds").tag("target_agent", "billing").timer().count())
                .isEqualTo(3);
    }

    @Test
    void aRefusedHopIsCountedButNotTimedAsAPeer() {
        var registry = new SimpleMeterRegistry();

        A2aHopMetrics.hop(registry, hop("t1", "billing", true, "A2A_POLICY_DENIED", 0, 2));

        assertThat(registry.get("a2a_hops_total").tag("outcome", "error").counter().count()).isEqualTo(1.0);
        assertThat(registry.find("a2a_hop_latency_seconds").timer()).isNull();
    }

    @Test
    void noRegistryAndMissingFieldsNeverThrow() {
        assertThatCode(() -> A2aHopMetrics.hop(null, hop(null, null, false, null, 200, 1))).doesNotThrowAnyException();
        var registry = new SimpleMeterRegistry();
        A2aHopMetrics.hop(registry, hop(null, null, false, null, 200, 1));
        assertThat(registry.get("a2a_hops_total").tag("workspace", "unknown").counter().count()).isEqualTo(1.0);
    }

    /** The live check on rc2 found trace_id twice in one JSON log line: once from the MDC, once as a field. */
    @Test
    void theHopLineCarriesTraceIdOnceWhetherOrNotTheMdcHasIt() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.dvarahq.a2a.hop");
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            org.slf4j.MDC.put("trace_id", "tr-1");
            A2aHopMetrics.hop(null, hop("t1", "billing", false, null, 200, 5));
            org.slf4j.MDC.remove("trace_id");
            A2aHopMetrics.hop(null, hop("t1", "billing", false, null, 200, 5));
        } finally {
            org.slf4j.MDC.remove("trace_id");
            logger.detachAppender(appender);
        }
        java.util.function.Function<ch.qos.logback.classic.spi.ILoggingEvent, Long> fieldCount = e ->
                e.getKeyValuePairs() == null ? 0L
                        : e.getKeyValuePairs().stream().filter(kv -> "trace_id".equals(kv.key)).count();
        assertThat(appender.list).hasSize(2);
        assertThat(fieldCount.apply(appender.list.get(0))).as("the MDC already has it").isZero();
        assertThat(fieldCount.apply(appender.list.get(1))).as("no MDC, so the field carries it").isEqualTo(1L);
        assertThat(appender.list).allSatisfy(e -> assertThat(e.getFormattedMessage()).contains("trace_id=tr-1"));
    }

    private static A2aHopRecord hop(String ws, String agent, boolean error, String code, int status, long ms) {
        return A2aHopRecord.builder().id("h").workspaceId(ws).targetAgentId(agent).operation("message/send")
                .error(error).errorCode(code).httpStatus(status).latencyMs(ms).traceId("tr-1").sessionId("s-1")
                .build();
    }
}
