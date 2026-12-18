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

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.upstream.EffectiveMcpTransport;
import com.dvarahq.mcp.core.upstream.McpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestBridgeUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestMcpUpstreamConnector;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

/**
 * Terminal filter — forwards the governed MCP request to its upstream server, dispatching
 * by the server's {@code transport}:
 * <ul>
 *   <li>{@code REST} (and the deprecated {@code HTTP_SSE}) → {@link RestMcpUpstreamConnector}
 *       (legacy bespoke {@code POST <url>/tools/call}; unchanged behaviour).</li>
 *   <li>{@code STREAMABLE_HTTP} / {@code SSE} / {@code STDIO} → {@link NativeMcpUpstreamConnector}
 *       (native MCP / JSON-RPC via the MCP Java SDK client).</li>
 * </ul>
 * The connector returns a transport-agnostic {@link McpResponse}; this filter only owns
 * the {@code mcp.server.call} observation so the dispatch is invisible to the rest of the
 * governance chain.
 */
public class McpRoutingFilter implements McpFilter {

    private final RestMcpUpstreamConnector restConnector;
    private final NativeMcpUpstreamConnector nativeConnector;
    private final RestBridgeUpstreamConnector restBridgeConnector;
    private final ObservationRegistry observationRegistry;

    public McpRoutingFilter(RestMcpUpstreamConnector restConnector,
                            NativeMcpUpstreamConnector nativeConnector,
                            RestBridgeUpstreamConnector restBridgeConnector,
                            ObservationRegistry observationRegistry) {
        this.restConnector = restConnector;
        this.nativeConnector = nativeConnector;
        this.restBridgeConnector = restBridgeConnector;
        this.observationRegistry = observationRegistry;
    }

    /** The legacy HTTP+SSE sunset; absent, SSE is used as before and not recorded. */
    private com.dvarahq.mcp.core.upstream.LegacyTransportSunset legacyTransportSunset;

    public void setLegacyTransportSunset(com.dvarahq.mcp.core.upstream.LegacyTransportSunset sunset) {
        this.legacyTransportSunset = sunset;
    }

    /** A span per upstream call, whose trace context the call carries to the server. */
    private com.dvarahq.mcp.core.upstream.McpUpstreamTracing tracing =
            com.dvarahq.mcp.core.upstream.McpUpstreamTracing.NONE;

    public void setTracing(com.dvarahq.mcp.core.upstream.McpUpstreamTracing tracing) {
        this.tracing = com.dvarahq.mcp.core.upstream.McpUpstreamTracing.orNone(tracing);
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpServer server = request.getResolvedServer();
        if (com.dvarahq.mcp.core.McpDiscovery.METHOD.equals(request.getOperation())) {
            // Discovery is answered here, for this server as the workspace sees it, and never forwarded.
            return discover(server);
        }
        if (legacyTransportSunset != null) {
            java.util.Optional<McpResponse> refused =
                    legacyTransportSunset.refusal(server, request.getOperation(), request.getTraceId());
            if (refused.isPresent()) {
                return refused.get();
            }
        }
        if (nativeConnector != null && nativeConnector.stdioDisabled()
                && com.dvarahq.mcp.core.upstream.StdioSwitch.covers(server)) {
            // STDIO is turned off on this gateway. No process is started and the upstream is not reached; the
            // call's audit event and tool-call row record the gateway's decision, DENY, beside the code.
            request.setPolicyDecision("DENY");
            return com.dvarahq.mcp.core.upstream.StdioSwitch.refusal(server);
        }
        String unpinned = nativeConnector != null ? nativeConnector.refusesUnpinned(server) : null;
        if (unpinned != null) {
            // The workspace refuses servers that are not pinned, and this one is not. Nothing is started or
            // connected to; the call's audit event and tool-call row record the gateway's decision, DENY.
            request.setPolicyDecision("DENY");
            return com.dvarahq.mcp.core.upstream.UnpinnedServerRefusal.response(server, unpinned);
        }
        McpUpstreamConnector connector = connectorFor(server);
        // The call reaches its upstream here; the cap filter counts it only once this is marked.
        com.dvarahq.gateway.core.tier.GovernedCallAdmission.reached();

        Observation obs = Observation.createNotStarted("mcp.server.call", observationRegistry)
                .lowCardinalityKeyValue("server_id", request.getServerId() != null ? request.getServerId() : "unknown")
                .lowCardinalityKeyValue("operation", request.getOperation() != null ? request.getOperation() : "unknown")
                .lowCardinalityKeyValue("transport",
                        server.getTransport() != null ? server.getTransport().name() : "REST");
        if (request.getToolName() != null) {
            obs.lowCardinalityKeyValue("tool_name", request.getToolName());
        }
        obs.start();
        try (var call = tracing.start(request, server)) {
            obs.event(Observation.Event.of("mcp_request_sent"));
            McpResponse response;
            try {
                response = connector.forward(request);
            } catch (RuntimeException e) {
                call.error(e);
                throw e;
            }
            call.outcome(response);
            obs.event(Observation.Event.of("mcp_response_received"));
            obs.highCardinalityKeyValue("http_status", String.valueOf(response.getHttpStatus()));
            obs.highCardinalityKeyValue("latency_ms", String.valueOf(response.getLatencyMs()));
            obs.highCardinalityKeyValue("response_bytes", String.valueOf(response.getResponseBytes()));
            if (com.dvarahq.mcp.core.upstream.McpResponseTooLarge.CODE.equals(response.getErrorCode())) {
                // The gateway refused the answer, so the call's audit event and tool-call row record the
                // gateway's decision, DENY, beside the code, as for any other governed refusal.
                request.setPolicyDecision("DENY");
            }
            return response;
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }
    }

    /**
     * {@code server/discover} on the REST surface: the gateway's answer for one server. The registry filter has
     * already resolved it in the calling workspace and refused one that is not ACTIVE, so it offers {@code tools} when
     * the server's synced catalog has any. No tool, and nothing of the server's own answer, is included.
     */
    private static McpResponse discover(McpServer server) {
        boolean tools = server != null && server.getToolCatalog() != null && !server.getToolCatalog().isEmpty();
        java.util.Map<String, Object> body = com.dvarahq.mcp.core.McpDiscovery.result(
                com.dvarahq.mcp.core.McpDiscovery.SUPPORTED_PROTOCOL_VERSIONS, tools, null,
                com.dvarahq.mcp.core.McpDiscovery.jarVersion());
        return McpResponse.builder().httpStatus(200).body(body).latencyMs(0).responseBytes(0).build();
    }

    /**
     * Selects the connector by the server's effective transport. {@link EffectiveMcpTransport} resolves the
     * legacy {@code HTTP_SSE} value and a null transport to REST, and tool sync reads the same resolution, so a
     * server is synced over the protocol it is called with.
     */
    private McpUpstreamConnector connectorFor(McpServer server) {
        McpTransport transport = EffectiveMcpTransport.of(server.getTransport());
        if (RestBridgeUpstreamConnector.handles(transport)) {
            return restBridgeConnector;
        }
        if (NativeMcpUpstreamConnector.handles(transport)) {
            return nativeConnector;
        }
        return restConnector;
    }

    @Override
    public int order() {
        return 800;
    }
}
