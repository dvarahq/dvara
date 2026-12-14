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

import com.dvarahq.a2a.core.A2aProtocolVersions;
import com.dvarahq.core.util.JsonMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The plane reads each request's A2A version and refuses one it does not serve. */
class A2aVersionFilterTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @SuppressWarnings("unchecked")
    private A2aVersionFilter filter(A2aProtocolVersions policy) {
        ObjectProvider<A2aProtocolVersions> versions = mock(ObjectProvider.class);
        when(versions.getIfAvailable(any())).thenReturn(policy);
        ObjectProvider<MeterRegistry> meters = mock(ObjectProvider.class);
        when(meters.getIfAvailable()).thenReturn(registry);
        return new A2aVersionFilter(versions, meters);
    }

    /** The filter with the status setting given. */
    @SuppressWarnings("unchecked")
    private A2aVersionFilter filter(A2aProtocolVersions policy, com.dvarahq.a2a.core.A2aRpcErrorStatus.Mode mode) {
        ObjectProvider<A2aProtocolVersions> versions = mock(ObjectProvider.class);
        when(versions.getIfAvailable(any())).thenReturn(policy);
        ObjectProvider<MeterRegistry> meters = mock(ObjectProvider.class);
        when(meters.getIfAvailable()).thenReturn(registry);
        ObjectProvider<com.dvarahq.a2a.core.A2aRpcErrorStatus> status = mock(ObjectProvider.class);
        when(status.getIfAvailable()).thenReturn(new com.dvarahq.a2a.core.A2aRpcErrorStatus(mode));
        return new A2aVersionFilter(versions, meters, status);
    }

    private static MockHttpServletRequest send(String version) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/a2a/planner/message:send");
        req.setAttribute(A2aTraceIdFilter.ATTR, "tr-1");
        if (version != null) {
            req.addHeader("A2A-Version", version);
        }
        return req;
    }

    private double count(String version) {
        var c = registry.find("a2a_requests_by_protocol_version_total").tag("version", version).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void aRequestThatNamesNoVersionIsServedAs03() throws Exception {
        MockHttpServletRequest req = send(null);
        MockFilterChain chain = new MockFilterChain();

        filter(new A2aProtocolVersions(false)).doFilter(req, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("the request went on").isNotNull();
        assertThat(A2aVersionFilter.version(req)).isEqualTo("0.3");
        assertThat(A2aVersionFilter.source(req)).isEqualTo("none");
        assertThat(count("0.3")).isEqualTo(1);
    }

    @Test
    void anUnsupportedVersionIsRefusedWithVersionNotSupportedError() throws Exception {
        MockHttpServletRequest req = send("0.5");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(new A2aProtocolVersions(false)).doFilter(req, resp, chain);

        assertThat(chain.getRequest()).as("nothing past the filter ran").isNull();
        assertThat(resp.getStatus()).as("a JSON-RPC error is answered with 200 by default").isEqualTo(200);
        Map<?, ?> body = JsonMapper.instance().readValue(resp.getContentAsString(), Map.class);
        assertThat(body.get("jsonrpc")).isEqualTo("2.0");
        Map<?, ?> error = (Map<?, ?>) body.get("error");
        assertThat(error.get("code")).isEqualTo(-32009);
        assertThat(error.get("message")).asString().contains("0.5").contains("0.3");
        Map<?, ?> data = (Map<?, ?>) error.get("data");
        assertThat(data.get("supportedVersions")).isEqualTo(List.of("0.3"));
        assertThat(data.get("requestedVersion")).isEqualTo("0.5");
        assertThat(data.get("code")).isEqualTo("a2a_version_not_supported");
        assertThat(data.get("trace_id")).isEqualTo("tr-1");
        assertThat(req.getAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE)).isEqualTo("a2a_version_not_supported");
        // The class of the refusal is kept for the access log and the metric.
        assertThat(req.getAttribute(A2aAccessLogFilter.ATTR_RPC_CODE)).isEqualTo(-32009);
        assertThat(req.getAttribute(A2aAccessLogFilter.ATTR_ERROR_REASON)).isEqualTo("VERSION_NOT_SUPPORTED");
        assertThat(count("unsupported")).isEqualTo(1);
        assertThat(registry.find("a2a_requests_by_protocol_version_total").tag("version", "0.5").counter())
                .as("the caller's text is never a label").isNull();
    }

    @Test
    void version10IsRefusedUntilSwitchedOn() throws Exception {
        MockHttpServletResponse off = new MockHttpServletResponse();
        filter(new A2aProtocolVersions(false)).doFilter(send("1.0"), off, new MockFilterChain());
        assertThat(off.getStatus()).isEqualTo(200);
        assertThat(JsonMapper.instance().readValue(off.getContentAsString(), Map.class).get("error"))
                .asString().contains("-32009");

        MockHttpServletRequest req = send("1.0");
        MockFilterChain chain = new MockFilterChain();
        filter(new A2aProtocolVersions(true)).doFilter(req, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(A2aVersionFilter.version(req)).isEqualTo("1.0");
        assertThat(A2aVersionFilter.source(req)).isEqualTo("header");
    }

    @Test
    void theQueryParameterIsReadWhenThereIsNoHeader() throws Exception {
        MockHttpServletRequest req = send(null);
        req.setQueryString("x=1&A2A-Version=0.5");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter(new A2aProtocolVersions(false)).doFilter(req, resp, new MockFilterChain());
        assertThat(resp.getStatus()).isEqualTo(200);
        assertThat(req.getAttribute(A2aAccessLogFilter.ATTR_RPC_CODE)).isEqualTo(-32009);

        assertThat(A2aVersionFilter.queryParameter("a2a-version=0.3")).isEqualTo("0.3");
        assertThat(A2aVersionFilter.queryParameter("A2A%2DVersion=1%2E0")).isEqualTo("1.0");
        assertThat(A2aVersionFilter.queryParameter("other=1")).isNull();
        assertThat(A2aVersionFilter.queryParameter(null)).isNull();
    }

    /** The setting restores the refusal's own status; a request that is not a POST is not a JSON-RPC call. */
    @Test
    void theRefusalSettingRestores400AndANonPostKeepsIt() throws Exception {
        MockHttpServletResponse refusal = new MockHttpServletResponse();
        filter(new A2aProtocolVersions(false), com.dvarahq.a2a.core.A2aRpcErrorStatus.Mode.REFUSAL)
                .doFilter(send("0.5"), refusal, new MockFilterChain());
        assertThat(refusal.getStatus()).isEqualTo(400);

        MockHttpServletResponse ok = new MockHttpServletResponse();
        filter(new A2aProtocolVersions(false), com.dvarahq.a2a.core.A2aRpcErrorStatus.Mode.OK)
                .doFilter(send("0.5"), ok, new MockFilterChain());
        assertThat(ok.getStatus()).isEqualTo(200);

        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/a2a/planner");
        get.addHeader("A2A-Version", "0.5");
        MockHttpServletResponse plain = new MockHttpServletResponse();
        filter(new A2aProtocolVersions(false), com.dvarahq.a2a.core.A2aRpcErrorStatus.Mode.OK)
                .doFilter(get, plain, new MockFilterChain());
        assertThat(plain.getStatus()).isEqualTo(400);
    }

    /** The card is how a client learns the versions; a push notification is a peer's delivery, not a client call. */
    @Test
    void theAgentCardAndPushNotificationsAreNotChecked() {
        var f = filter(new A2aProtocolVersions(false));
        assertThat(f.shouldNotFilter(new MockHttpServletRequest("GET", "/a2a/planner/.well-known/agent-card.json")))
                .isTrue();
        assertThat(f.shouldNotFilter(new MockHttpServletRequest("POST", "/a2a/planner/push:notify/cb-1"))).isTrue();
        assertThat(f.shouldNotFilter(new MockHttpServletRequest("POST", "/a2a/planner/tasks:get"))).isFalse();
        assertThat(f.shouldNotFilter(new MockHttpServletRequest("POST", "/v1/chat/completions"))).isTrue();
    }
}
