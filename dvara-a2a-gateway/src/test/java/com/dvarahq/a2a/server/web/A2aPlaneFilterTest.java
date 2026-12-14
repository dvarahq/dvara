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
package com.dvarahq.a2a.server.web;

import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The A2A plane's access log and request metric. */
class A2aPlaneFilterTest {

    private static MockHttpServletRequest request(String uri) {
        return new MockHttpServletRequest("POST", uri);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MeterRegistry> provider(MeterRegistry registry) {
        ObjectProvider<MeterRegistry> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(registry);
        return p;
    }

    @Test
    void bothFiltersCoverA2aPathsIncludingPercentEncodedOnesAndNothingElse() {
        var accessLog = new A2aAccessLogFilter();
        var metrics = new A2aMetricsFilter(provider(new SimpleMeterRegistry()));
        for (String a2a : java.util.List.of("/a2a/planner/message:send", "/%61%32a/planner/message:send")) {
            assertThat(accessLog.shouldNotFilter(request(a2a))).as(a2a).isFalse();
            assertThat(metrics.shouldNotFilter(request(a2a))).as(a2a).isFalse();
        }
        for (String other : java.util.List.of("/v1/chat/completions", "/mcp/srv/tools/call")) {
            assertThat(accessLog.shouldNotFilter(request(other))).as(other).isTrue();
            assertThat(metrics.shouldNotFilter(request(other))).as(other).isTrue();
        }
    }

    /** The open runtime's access-log and metrics filters skip a path unless the LLM plane owns it. */
    @Test
    void theLlmPlaneDoesNotOwnA2aPaths() {
        assertThat(GatewayPlane.LLM.owns("/a2a/planner/message:send")).isFalse();
        assertThat(GatewayPlane.A2A.owns("/a2a/planner/message:send")).isTrue();
    }

    @Test
    void theOperationIsFromAFixedSetAndTheRouteNeverCarriesAnId() {
        assertThat(A2aAccessLogFilter.operation("/a2a/planner/message:send")).isEqualTo("message:send");
        assertThat(A2aAccessLogFilter.operation("/a2a/planner/pushConfig:delete")).isEqualTo("pushConfig:delete");
        assertThat(A2aAccessLogFilter.operation("/a2a/planner/.well-known/agent-card.json")).isEqualTo("agent-card");
        assertThat(A2aAccessLogFilter.operation("/a2a/planner/anything-else")).isEqualTo("other");
        assertThat(A2aAccessLogFilter.route("message:send")).isEqualTo("/a2a/{agentId}/message:send");
        assertThat(A2aAccessLogFilter.route("other")).isEqualTo("/a2a/**");
    }

    /** The JSON-RPC endpoint is logged under its template with or without a trailing slash. */
    @Test
    void theJsonRpcEndpointWithATrailingSlashHasTheEndpointsRoute() {
        assertThat(A2aAccessLogFilter.route(new MockHttpServletRequest("POST", "/a2a/planner"), "other"))
                .isEqualTo("/a2a/{agentId}");
        assertThat(A2aAccessLogFilter.route(new MockHttpServletRequest("POST", "/a2a/planner/"), "other"))
                .isEqualTo("/a2a/{agentId}");
        assertThat(A2aAccessLogFilter.route(new MockHttpServletRequest("POST", "/a2a//"), "other"))
                .isEqualTo("/a2a/**");
        assertThat(A2aAccessLogFilter.route(new MockHttpServletRequest("POST", "/a2a/planner/x"), "other"))
                .isEqualTo("/a2a/**");
    }

    @Test
    void aRefusedRequestIsCountedAndTimedWithItsStatusAndCode() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var filter = new A2aMetricsFilter(provider(registry));
        MockHttpServletRequest req = request("/a2a/planner/message:send");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        filter.doFilter(req, resp, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest r, jakarta.servlet.ServletResponse s) {
                r.setAttribute(A2aAccessLogFilter.ATTR_REQUEST, A2aRequest.builder()
                        .workspaceId("acme-travel").targetAgentId("planner").sessionId("trip-42").build());
                r.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, "A2A_POLICY_DENIED");
                r.setAttribute(A2aAccessLogFilter.ATTR_RPC_CODE, -32000);
                ((MockHttpServletResponse) s).setStatus(403);
            }
        });

        var counter = registry.find("a2a_requests_total").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0);
        assertThat(counter.getId().getTag("workspace")).isEqualTo("acme-travel");
        assertThat(counter.getId().getTag("operation")).isEqualTo("message:send");
        assertThat(counter.getId().getTag("status")).isEqualTo("403");
        assertThat(counter.getId().getTag("error_code")).isEqualTo("a2a_policy_denied");
        assertThat(counter.getId().getTag("rpc_code")).isEqualTo("-32000");
        assertThat(registry.find("a2a_request_duration_seconds").timer().count()).isEqualTo(1);
        // Bounded labels only: no agent, session or path.
        assertThat(counter.getId().getTags()).extracting(t -> t.getKey())
                .containsExactlyInAnyOrder("workspace", "operation", "status", "error_code", "rpc_code");
        assertThat(registry.find("a2a_request_duration_seconds").timer().getId().getTags())
                .extracting(t -> t.getKey()).containsExactlyInAnyOrder("operation", "status");
    }

    /**
     * A JSON-RPC refusal is answered with 200 by default, so the access-log line carries its class: the plane's
     * code, the JSON-RPC code and the reason.
     */
    @Test
    void theAccessLogLineCarriesTheJsonRpcCodeAndReason() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(A2aAccessLogFilter.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            new A2aAccessLogFilter().doFilter(request("/a2a/planner/message:send"), new MockHttpServletResponse(),
                    new MockFilterChain() {
                        @Override
                        public void doFilter(jakarta.servlet.ServletRequest r, jakarta.servlet.ServletResponse s) {
                            r.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, "a2a_policy_denied");
                            A2aAccessLogFilter.noteRpcError(r::setAttribute, com.dvarahq.a2a.core.A2aRpcErrors.response(
                                    "1", com.dvarahq.a2a.core.A2aRpcErrors.error("1.0", "A2A_POLICY_DENIED", null,
                                            "denied", "tr-1")));
                        }
                    });
        } finally {
            logger.detachAppender(appender);
        }
        var line = appender.list.stream().filter(e -> e.getFormattedMessage().startsWith("A2A request completed"))
                .findFirst().orElseThrow();
        java.util.Map<String, Object> kv = new java.util.HashMap<>();
        line.getKeyValuePairs().forEach(p -> kv.put(p.key, p.value));
        assertThat(kv).containsEntry("status", 200).containsEntry("error_code", "a2a_policy_denied")
                .containsEntry("rpc_code", -32000).containsEntry("error_reason", "A2A_POLICY_DENIED");
    }

    @Test
    void aRequestRefusedBeforeAuthenticationCountsUnderAnUnknownWorkspace() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var filter = new A2aMetricsFilter(provider(registry));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        resp.setStatus(401);

        filter.doFilter(request("/a2a/planner/.well-known/agent-card.json"), resp, new MockFilterChain());

        var counter = registry.find("a2a_requests_total").counter();
        assertThat(counter.getId().getTag("workspace")).isEqualTo("unknown");
        assertThat(counter.getId().getTag("operation")).isEqualTo("agent-card");
        assertThat(counter.getId().getTag("error_code")).isEqualTo("none");
        assertThat(counter.getId().getTag("rpc_code")).isEqualTo("none");
    }

    @Test
    void withNoRegistryTheRequestStillPasses() throws Exception {
        var filter = new A2aMetricsFilter(provider(null));
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request("/a2a/planner/message:send"), new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
    }
}
