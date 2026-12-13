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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.filter.McpRoutingFilter;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MCP 2026-07-28 deprecates the legacy HTTP+SSE transport ({@code transport=SSE}). An operator gets a date:
 * until it, a call over SSE works and is warned about and audited; from it, the gateway refuses to use SSE.
 */
class LegacyTransportSunsetTest {

    private static final Instant BEFORE = Instant.parse("2027-01-15T10:00:00Z");
    private static final Instant AFTER = Instant.parse("2027-07-28T00:00:01Z");

    private AuditWriter audit;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
    }

    private LegacyTransportSunset sunset(Instant now) {
        return new LegacyTransportSunset(LegacyTransportSunset.DEFAULT_SUNSET, audit, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static McpServer server(McpTransport transport) {
        return McpServer.builder().id("row-1").serverId("legacy").workspaceId("ws-a").transport(transport)
                .url("http://127.0.0.1:1").status(McpServerStatus.ACTIVE).build();
    }

    private static McpRequest call(McpServer server) {
        return McpRequest.builder().workspaceId("ws-a").serverId(server.getServerId()).operation("tools/call")
                .toolName("get_user").body(Map.of("name", "get_user")).resolvedServer(server).traceId("trace-1").build();
    }

    @Test
    void theDefaultSunsetIsTheSpecificationsEarliestRemovalDate() {
        assertThat(LegacyTransportSunset.DEFAULT_SUNSET).isEqualTo(LocalDate.parse("2027-07-28"));
    }

    @Test
    void beforeTheSunset_aCallOverSseGoesThrough_andIsAuditedOnceADay() {
        LegacyTransportSunset sunset = sunset(BEFORE);

        assertThat(sunset.refusal(server(McpTransport.SSE), "tools/call", "trace-1")).isEmpty();
        assertThat(sunset.refusal(server(McpTransport.SSE), "tools/call", "trace-2")).isEmpty();

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(1)).write(captor.capture());
        AuditEvent event = captor.getValue();
        assertThat(event.eventType()).isEqualTo("MCP_DEPRECATED_TRANSPORT_USED");
        assertThat(event.workspaceId()).isEqualTo("ws-a");
        assertThat(event.payload())
                .containsEntry("server_id", "legacy")
                .containsEntry("transport", "SSE")
                .containsEntry("operation", "tools/call")
                .containsEntry("deprecated_in", "2026-07-28")
                .containsEntry("sunset", "2027-07-28")
                .containsEntry("refused", false)
                .containsEntry("trace_id", "trace-1");
    }

    @Test
    void fromTheSunset_aCallOverSseIsRefused_withATypedCode_andAudited() {
        Optional<McpResponse> refused = sunset(AFTER).refusal(server(McpTransport.SSE), "tools/call", "trace-1");

        assertThat(refused).hasValueSatisfying(r -> {
            assertThat(r.getHttpStatus()).isEqualTo(410);
            assertThat(r.getErrorCode()).isEqualTo("mcp_transport_sunset");
            assertThat(r.getErrorMessage()).contains("2027-07-28").contains("STREAMABLE_HTTP");
        });
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(captor.capture());
        assertThat(captor.getValue().payload()).containsEntry("refused", true);
    }

    @Test
    void anOperatorCanMoveTheSunset() {
        LegacyTransportSunset later = new LegacyTransportSunset(LocalDate.parse("2028-01-01"), audit,
                Clock.fixed(AFTER, ZoneOffset.UTC));

        assertThat(later.refusal(server(McpTransport.SSE), "tools/call", null)).isEmpty();
    }

    @Test
    void otherTransportsAreNotTouched() {
        LegacyTransportSunset sunset = sunset(AFTER);

        for (McpTransport t : new McpTransport[]{McpTransport.STREAMABLE_HTTP, McpTransport.STDIO, McpTransport.REST,
                McpTransport.REST_BRIDGE, null}) {
            assertThat(sunset.refusal(server(t), "tools/call", null)).as(String.valueOf(t)).isEmpty();
        }
        verify(audit, never()).write(any());
    }

    @Test
    void fromTheSunset_aToolSyncOverSseIsRefused() {
        assertThatThrownBy(() -> sunset(AFTER).checkSync(server(McpTransport.SSE)))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("MCP_TRANSPORT_SUNSET"));
    }

    /** The routing filter asks before it forwards: after the sunset the upstream is never reached. */
    @Test
    void theRoutingFilterRefusesAnSseCallAfterTheSunset_withoutReachingTheUpstream() {
        NativeMcpUpstreamConnector nativeConnector = mock(NativeMcpUpstreamConnector.class);
        McpRoutingFilter filter = new McpRoutingFilter(new RestMcpUpstreamConnector(RestClient.create()),
                nativeConnector, new RestBridgeUpstreamConnector(RestClient.create(), new OpenApiToolSynthesizer()),
                ObservationRegistry.NOOP);
        filter.setLegacyTransportSunset(sunset(AFTER));

        McpResponse response = filter.filter(call(server(McpTransport.SSE)), req -> null);

        assertThat(response.getErrorCode()).isEqualTo("mcp_transport_sunset");
        verify(nativeConnector, never()).forward(any());
    }

    /** Before the sunset the routing filter forwards an SSE call as it always has. */
    @Test
    void theRoutingFilterForwardsAnSseCallBeforeTheSunset() {
        NativeMcpUpstreamConnector nativeConnector = mock(NativeMcpUpstreamConnector.class);
        when(nativeConnector.forward(any())).thenReturn(McpResponse.builder().httpStatus(200).body(Map.of()).build());
        McpRoutingFilter filter = new McpRoutingFilter(new RestMcpUpstreamConnector(RestClient.create()),
                nativeConnector, new RestBridgeUpstreamConnector(RestClient.create(), new OpenApiToolSynthesizer()),
                ObservationRegistry.NOOP);
        filter.setLegacyTransportSunset(sunset(BEFORE));

        McpResponse response = filter.filter(call(server(McpTransport.SSE)), req -> null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        verify(nativeConnector).forward(any());
    }
}
