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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestBridgeUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;

class McpRoutingFilterTest {

    @Test
    void successfulForward() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(builder).build();

        mockServer.expect(requestTo("http://mcp-server:9090/tools/call"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"result\": \"ok\"}", MediaType.APPLICATION_JSON));

        McpRoutingFilter filter = new McpRoutingFilter(
                new RestMcpUpstreamConnector(builder.build()),
                new NativeMcpUpstreamConnector(), new RestBridgeUpstreamConnector(builder.build(), new OpenApiToolSynthesizer()), ObservationRegistry.NOOP);
        McpFilterChain chain = req -> null; // should not be called

        McpServer server = McpServer.builder()
                .serverId("test-server")
                .url("http://mcp-server:9090")
                .status(McpServerStatus.ACTIVE)
                .build();

        McpRequest request = McpRequest.builder()
                .serverId("test-server")
                .operation("tools/call")
                .resolvedServer(server)
                .body(Map.of("name", "my-tool"))
                .traceId("trace-123")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("result", "ok");
        assertThat(response.getLatencyMs()).isGreaterThanOrEqualTo(0);
        assertThat(response.getResponseBytes()).isGreaterThan(0);
        assertThat(response.getErrorCode()).isNull();

        mockServer.verify();
    }

    /** The routing filter marks the call as reaching its upstream, which is when the cap counts it. */
    @Test
    void reachingTheUpstreamIsMarkedForTheCapCount() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(builder).build();
        mockServer.expect(requestTo("http://mcp-server:9090/tools/call"))
                .andRespond(withSuccess("{\"result\": \"ok\"}", MediaType.APPLICATION_JSON));
        McpRoutingFilter filter = new McpRoutingFilter(
                new RestMcpUpstreamConnector(builder.build()),
                new NativeMcpUpstreamConnector(), new RestBridgeUpstreamConnector(builder.build(), new OpenApiToolSynthesizer()), ObservationRegistry.NOOP);
        McpServer server = McpServer.builder().serverId("test-server").url("http://mcp-server:9090")
                .status(McpServerStatus.ACTIVE).build();
        McpRequest request = McpRequest.builder().serverId("test-server").operation("tools/call")
                .resolvedServer(server).body(Map.of("name", "my-tool")).traceId("trace-123").build();
        var counted = new java.util.concurrent.atomic.AtomicBoolean();

        com.dvarahq.gateway.core.tier.GovernedCallAdmission.run(
                () -> filter.filter(request, req -> null), () -> counted.set(true));

        assertThat(counted).isTrue();
    }

    @Test
    void upstreamErrorReturnsMcpUpstreamError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(builder).build();

        mockServer.expect(requestTo("http://mcp-server:9090/tools/call"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError().body("{\"error\": \"internal\"}"));

        McpRoutingFilter filter = new McpRoutingFilter(
                new RestMcpUpstreamConnector(builder.build()),
                new NativeMcpUpstreamConnector(), new RestBridgeUpstreamConnector(builder.build(), new OpenApiToolSynthesizer()), ObservationRegistry.NOOP);
        McpFilterChain chain = req -> null;

        McpServer server = McpServer.builder()
                .serverId("test-server")
                .url("http://mcp-server:9090")
                .status(McpServerStatus.ACTIVE)
                .build();

        McpRequest request = McpRequest.builder()
                .serverId("test-server")
                .operation("tools/call")
                .resolvedServer(server)
                .body(Map.of())
                .traceId("trace-456")
                .build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(500);
        assertThat(response.getResponseBytes()).isGreaterThan(0);
        assertThat(response.getErrorCode()).isEqualTo("mcp_upstream_error");

        mockServer.verify();
    }

    @Test
    void buildUrlNormalizesTrailingSlash() {
        assertThat(RestMcpUpstreamConnector.buildUrl("http://host:9090", "tools/call"))
                .isEqualTo("http://host:9090/tools/call");

        assertThat(RestMcpUpstreamConnector.buildUrl("http://host:9090/", "tools/call"))
                .isEqualTo("http://host:9090/tools/call");

        assertThat(RestMcpUpstreamConnector.buildUrl("http://host:9090", "/tools/call"))
                .isEqualTo("http://host:9090/tools/call");

        assertThat(RestMcpUpstreamConnector.buildUrl("http://host:9090/", "/tools/call"))
                .isEqualTo("http://host:9090/tools/call");
    }
    /**
     * The REST surface's {@code /mcp/{serverId}/server/discover} is answered by the gateway for that one server
     * as the calling workspace sees it. It is never forwarded, so the upstream's own answer, which knows nothing of the
     * workspace, never reaches the caller.
     */
    @Test
    @SuppressWarnings("unchecked")
    void serverDiscoverIsAnsweredByTheGateway_neverForwarded() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(builder).build(); // no request expected
        McpRoutingFilter filter = new McpRoutingFilter(
                new RestMcpUpstreamConnector(builder.build()),
                new NativeMcpUpstreamConnector(), new RestBridgeUpstreamConnector(builder.build(), new OpenApiToolSynthesizer()), ObservationRegistry.NOOP);
        McpServer server = McpServer.builder().serverId("stub-a").workspaceId("ws-a").url("http://mcp-server:9090")
                .status(McpServerStatus.ACTIVE)
                .toolCatalog(java.util.List.of(
                        com.dvarahq.gateway.core.mcp.McpToolDefinition.builder().name("delete_report").build()))
                .build();
        McpRequest request = McpRequest.builder().serverId("stub-a").workspaceId("ws-a").operation("server/discover")
                .resolvedServer(server).body(Map.of()).build();

        McpResponse response = filter.filter(request, req -> null);

        mockServer.verify();
        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("resultType", "complete")
                .containsEntry("supportedVersions", java.util.List.of("2026-07-28", "2025-11-25", "2025-06-18"));
        assertThat((Map<String, Object>) response.getBody().get("capabilities")).containsKey("tools");
        assertThat(response.getBody().toString()).doesNotContain("delete_report");
    }

    /** A server whose catalog is empty is not discovered as offering tools. */
    @Test
    @SuppressWarnings("unchecked")
    void serverDiscoverOfAServerWithNoToolsOffersNone() {
        RestClient.Builder builder = RestClient.builder();
        McpRoutingFilter filter = new McpRoutingFilter(
                new RestMcpUpstreamConnector(builder.build()),
                new NativeMcpUpstreamConnector(), new RestBridgeUpstreamConnector(builder.build(), new OpenApiToolSynthesizer()), ObservationRegistry.NOOP);
        McpServer server = McpServer.builder().serverId("empty").workspaceId("ws-a").url("http://mcp-server:9090")
                .status(McpServerStatus.ACTIVE).build();
        McpRequest request = McpRequest.builder().serverId("empty").workspaceId("ws-a").operation("server/discover")
                .resolvedServer(server).body(Map.of()).build();

        McpResponse response = filter.filter(request, req -> null);

        assertThat((Map<String, Object>) response.getBody().get("capabilities")).doesNotContainKey("tools");
    }
}
