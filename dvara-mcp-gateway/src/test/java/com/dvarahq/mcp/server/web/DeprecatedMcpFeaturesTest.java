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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MCP 2026-07-28 deprecates Roots, Sampling and Logging. The gateway offers none of them, and a client that
 * still relies on one is warned about and recorded, so an operator can find it before the features go.
 */
class DeprecatedMcpFeaturesTest {

    private static final McpTransportContext CTX = McpTransportContext.create(Map.of(
            DvaraNativeMcpHandler.WORKSPACE_KEY, "workspace-1",
            DvaraNativeMcpHandler.API_KEY_KEY, "gw_rawkey",
            DvaraNativeMcpHandler.TRACE_KEY, "trace-1"));

    private AuditWriter audit;
    private AtomicReference<Instant> now;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        McpServerRepository repo = mock(McpServerRepository.class);
        when(repo.findByWorkspaceId("workspace-1")).thenReturn(List.of());
        handler = new DvaraNativeMcpHandler(repo, mock(McpGatewayService.class), guardrail,
                new JacksonMcpJsonMapperSupplier().get(), mock(VirtualMcpResolver.class));
        now = new AtomicReference<>(Instant.parse("2026-10-01T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        handler.setDeprecatedFeatures(new DeprecatedMcpFeatures(audit, clock));
    }

    private JSONRPCResponse call(String method, Object params) {
        return handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 1, params)).block();
    }

    private static Map<String, Object> initParams(Map<String, Object> capabilities) {
        return Map.of("protocolVersion", "2025-06-18",
                "capabilities", capabilities,
                "clientInfo", Map.of("name", "desktop-agent", "version", "3.2.1"));
    }

    private List<AuditEvent> events() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void aClientDeclaringRootsAndSamplingIsRecordedOncePerFeature() {
        JSONRPCResponse resp = call("initialize", initParams(Map.of(
                "roots", Map.of("listChanged", true), "sampling", Map.of())));

        // The handshake still succeeds, and the gateway still offers tools only.
        assertThat(resp.error()).isNull();
        McpSchema.InitializeResult result = (McpSchema.InitializeResult) resp.result();
        assertThat(result.capabilities().logging()).isNull();
        assertThat(result.capabilities().tools()).isNotNull();

        List<AuditEvent> events = events();
        assertThat(events).hasSize(2);
        assertThat(events).allSatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(DeprecatedMcpFeatures.EVENT_TYPE);
            assertThat(e.workspaceId()).isEqualTo("workspace-1");
            assertThat(e.payload()).containsEntry("usage", "client_capability")
                    .containsEntry("client_name", "desktop-agent")
                    .containsEntry("client_version", "3.2.1")
                    .containsEntry("requested_protocol_version", "2025-06-18")
                    .containsEntry("deprecated_in", "2026-07-28")
                    .containsEntry("removal_not_before", "2027-07-28")
                    .containsEntry("gateway_support", "none")
                    .containsEntry("trace_id", "trace-1");
        });
        assertThat(events).extracting(e -> e.payload().get("feature")).containsExactlyInAnyOrder("roots", "sampling");
    }

    @Test
    void aClientDeclaringNeitherIsNotRecorded() {
        call("initialize", initParams(Map.of("elicitation", Map.of())));
        call("tools/list", Map.of());
        call("ping", Map.of());

        verify(audit, never()).write(any());
    }

    @Test
    void loggingSetLevelIsRefusedAndRecorded() {
        JSONRPCResponse resp = call("logging/setLevel", Map.of("level", "debug"));

        assertThat(resp.error()).isNotNull();
        assertThat(resp.error().code()).isEqualTo(-32601);
        assertThat(resp.error().message()).contains("logging/setLevel").contains("deprecated");

        List<AuditEvent> events = events();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).payload()).containsEntry("feature", "logging")
                .containsEntry("usage", "method")
                .containsEntry("method", "logging/setLevel");
    }

    @Test
    void aRootsChangeNotificationIsRecorded() {
        handler.handleNotification(CTX, new JSONRPCNotification(McpSchema.JSONRPC_VERSION,
                "notifications/roots/list_changed", Map.of())).block();

        List<AuditEvent> events = events();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).payload()).containsEntry("feature", "roots")
                .containsEntry("usage", "notification")
                .containsEntry("method", "notifications/roots/list_changed");
    }

    /** 2026-07-28 has no initialize: capabilities and the log level travel in each request's _meta. */
    @Test
    void capabilitiesAndLogLevelInMetaAreRecorded() {
        call("tools/list", Map.of("_meta", Map.of(
                "io.modelcontextprotocol/protocolVersion", "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities", Map.of("sampling", Map.of()),
                "io.modelcontextprotocol/clientInfo", Map.of("name", "stateless-agent", "version", "9"),
                "io.modelcontextprotocol/logLevel", "debug")));

        List<AuditEvent> events = events();
        assertThat(events).extracting(e -> e.payload().get("feature") + "/" + e.payload().get("usage"))
                .containsExactlyInAnyOrder("sampling/client_capability", "logging/request_meta");
        assertThat(events).allSatisfy(e -> assertThat(e.payload())
                .containsEntry("client_name", "stateless-agent")
                .containsEntry("requested_protocol_version", "2026-07-28"));
    }

    @Test
    void theSameClientIsRecordedOnceADayPerFeature() {
        Map<String, Object> params = initParams(Map.of("roots", Map.of()));
        call("initialize", params);
        call("initialize", params);
        now.set(now.get().plus(Duration.ofHours(23)));
        call("initialize", params);
        verify(audit, times(1)).write(any());

        now.set(now.get().plus(Duration.ofHours(2)));
        call("initialize", params);
        verify(audit, times(2)).write(any());
    }

    @Test
    void aFailingAuditWriterDoesNotBreakTheHandshake() {
        org.mockito.Mockito.doThrow(new IllegalStateException("store down")).when(audit).write(any());

        JSONRPCResponse resp = call("initialize", initParams(Map.of("sampling", Map.of())));

        assertThat(resp.error()).isNull();
    }
}
