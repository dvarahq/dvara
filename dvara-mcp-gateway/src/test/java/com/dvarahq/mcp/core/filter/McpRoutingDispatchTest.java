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
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestBridgeUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tier-2 dispatch slice for I1b: the routing filter must pick the upstream
 * connector by {@code McpServer.transport} — legacy REST stays REST; the native
 * transports go to the SDK-backed connector; the deprecated {@code HTTP_SSE} and a null
 * transport fall back to REST (the proxy only ever spoke REST for those).
 */
class McpRoutingDispatchTest {

    private RestMcpUpstreamConnector rest;
    private NativeMcpUpstreamConnector native_;
    private RestBridgeUpstreamConnector restBridge;
    private McpRoutingFilter filter;
    private final McpFilterChain chain = req -> null; // terminal — never invoked

    @BeforeEach
    void setUp() {
        rest = mock(RestMcpUpstreamConnector.class);
        native_ = mock(NativeMcpUpstreamConnector.class);
        restBridge = mock(RestBridgeUpstreamConnector.class);
        when(rest.forward(any())).thenReturn(ok());
        when(native_.forward(any())).thenReturn(ok());
        when(restBridge.forward(any())).thenReturn(ok());
        filter = new McpRoutingFilter(rest, native_, restBridge, ObservationRegistry.NOOP);
    }

    @Test
    void restBridgeTransport_usesRestBridgeConnector() {
        dispatch(McpTransport.REST_BRIDGE);
        verify(restBridge).forward(any());
        verify(rest, never()).forward(any());
        verify(native_, never()).forward(any());
    }

    private static McpResponse ok() {
        return McpResponse.builder().httpStatus(200).body(Map.of()).latencyMs(1).responseBytes(2).build();
    }

    private McpResponse dispatch(McpTransport transport) {
        McpServer server = McpServer.builder().serverId("s").url("http://up:9090").transport(transport).build();
        McpRequest request = McpRequest.builder()
                .serverId("s").operation("tools/call").resolvedServer(server).body(Map.of()).build();
        return filter.filter(request, chain);
    }

    /** STDIO off; a STDIO call never reaches a connector, is answered mcp_stdio_disabled and recorded DENY. */
    @Test
    void stdioOff_aStdioCallIsRefusedBeforeAnyConnector() {
        when(native_.stdioDisabled()).thenReturn(true);
        McpServer server = McpServer.builder().serverId("s").transport(McpTransport.STDIO).command("npx").build();
        McpRequest request = McpRequest.builder()
                .serverId("s").operation("tools/call").resolvedServer(server).body(Map.of()).build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_stdio_disabled");
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");
        verify(native_, never()).forward(any());
        verify(rest, never()).forward(any());
    }

    /** STDIO off does not touch an HTTP server: it is forwarded as before. */
    @Test
    void stdioOff_anHttpServerIsForwardedAsBefore() {
        when(native_.stdioDisabled()).thenReturn(true);

        McpResponse response = dispatch(McpTransport.STREAMABLE_HTTP);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(native_).forward(any());
    }

    @Test
    void restTransport_usesRestConnector() {
        dispatch(McpTransport.REST);
        verify(rest).forward(any());
        verify(native_, never()).forward(any());
    }

    @Test
    void nullTransport_fallsBackToRest() {
        dispatch(null);
        verify(rest).forward(any());
        verify(native_, never()).forward(any());
    }

    @Test
    @SuppressWarnings("deprecation")
    void legacyHttpSse_fallsBackToRest() {
        dispatch(McpTransport.HTTP_SSE);
        verify(rest).forward(any());
        verify(native_, never()).forward(any());
    }

    @Test
    void streamableHttp_usesNativeConnector() {
        dispatch(McpTransport.STREAMABLE_HTTP);
        verify(native_).forward(any());
        verify(rest, never()).forward(any());
    }

    @Test
    void sse_usesNativeConnector() {
        dispatch(McpTransport.SSE);
        verify(native_).forward(any());
        verify(rest, never()).forward(any());
    }

    @Test
    void stdio_usesNativeConnector() {
        McpResponse r = dispatch(McpTransport.STDIO);
        assertThat(r.getHttpStatus()).isEqualTo(200);
        verify(native_).forward(any());
        verify(rest, never()).forward(any());
    }
}
