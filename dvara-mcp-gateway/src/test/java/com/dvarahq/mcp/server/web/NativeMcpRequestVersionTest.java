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

import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.filter.McpToolInputSchemaFilter;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Each request carries its own protocol revision (the {@code MCP-Protocol-Version} header, else {@code _meta}),
 * and the answer follows it, so one endpoint serves clients on different revisions. A 2026-07-28 request's
 * {@code _meta} also says who the client is; that goes to the governed request for the audit record.
 */
class NativeMcpRequestVersionTest {

    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        gateway = mock(McpGatewayService.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        handler = new DvaraNativeMcpHandler(mock(McpServerRepository.class), gateway, guardrail,
                new JacksonMcpJsonMapperSupplier().get(), mock(VirtualMcpResolver.class), "9.9.9");
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(400)
                .errorCode(McpToolInputSchemaFilter.ARGS_INVALID)
                .errorMessage("Argument 'q' must be a string").body(Map.of()).build());
    }

    private JSONRPCResponse call(String headerVersion, Map<String, Object> meta) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1");
        ctx.put(DvaraNativeMcpHandler.TRACE_KEY, "trace-1");
        if (headerVersion != null) {
            ctx.put(DvaraNativeMcpHandler.PROTOCOL_KEY, headerVersion);
        }
        Map<String, Object> params = new HashMap<>(Map.of("name", "github__search", "arguments", Map.of("q", 1)));
        if (meta != null) {
            params.put("_meta", meta);
        }
        return handler.handleRequest(McpTransportContext.create(ctx),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, "tools/call", 1, params)).block();
    }

    /** 2025-06-18 lists invalid arguments among protocol errors. */
    @Test
    void on2025_06_18InvalidArgumentsAreAProtocolError() {
        JSONRPCResponse response = call("2025-06-18", null);

        assertThat(response.error()).isNotNull();
        assertThat(response.error().code()).isEqualTo(-32602);
        assertThat(response.error().message()).contains("'q'");
    }

    /** 2025-11-25 and later make them a tool result the model can read and correct. */
    @Test
    void on2025_11_25InvalidArgumentsAreAToolResult() {
        JSONRPCResponse response = call("2025-11-25", null);

        assertThat(response.error()).isNull();
        assertThat(((McpSchema.CallToolResult) response.result()).isError()).isTrue();
    }

    /** The version can come from _meta when there is no header, as a 2026-07-28 request may send it. */
    @Test
    void theVersionInMetaIsUsedWhenThereIsNoHeader() {
        assertThat(call(null, Map.of("io.modelcontextprotocol/protocolVersion", "2025-06-18")).error().code())
                .isEqualTo(-32602);
    }

    /**
     * A request that names no revision is on the one the handshake revisions say to assume, 2025-03-26, which
     * lists invalid arguments among protocol errors. It was a tool result before, as if it were on 2025-11-25.
     */
    @Test
    void aRequestThatNamesNoRevisionGetsTheAssumedRevisionsAnswer() {
        JSONRPCResponse response = call(null, null);

        assertThat(response.error()).as("no version: the assumed 2025-03-26 rule").isNotNull();
        assertThat(response.error().code()).isEqualTo(-32602);
        ArgumentCaptor<McpRequest> captor = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(captor.capture());
        assertThat(captor.getValue().getMcpProtocolVersion()).isNull();
        assertThat(captor.getValue().getMcpProtocolVersionSource()).isEqualTo("none");
    }

    @Test
    void theClientsDescriptionInMetaReachesTheGovernedRequest() {
        call("2026-07-28", Map.of(
                "io.modelcontextprotocol/clientInfo", Map.of("name", "claude-code", "version", "2.1"),
                "io.modelcontextprotocol/clientCapabilities", Map.of("extensions", Map.of(), "elicitation", Map.of())));

        ArgumentCaptor<McpRequest> captor = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(captor.capture());
        McpRequest governed = captor.getValue();
        assertThat(governed.getMcpProtocolVersion()).isEqualTo("2026-07-28");
        assertThat(governed.getMcpProtocolVersionSource()).isEqualTo("header");
        assertThat(governed.getMcpClientName()).isEqualTo("claude-code");
        assertThat(governed.getMcpClientVersion()).isEqualTo("2.1");
        assertThat(governed.getMcpClientCapabilities()).isEqualTo(List.of("elicitation", "extensions"));
    }
}
