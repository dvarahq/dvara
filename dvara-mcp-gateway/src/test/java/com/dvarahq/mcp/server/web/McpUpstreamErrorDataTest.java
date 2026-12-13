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
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A server's own JSON-RPC error, passed back to the client: the fields MCP's schema defines for that error are where
 * the schema puts them, beside the gateway's own ({@code dvara_code}, {@code http_status}, {@code trace_id}) and the
 * server's data as it came ({@code upstream_data}).
 *
 * <p>The {@code -32021} {@code MissingRequiredClientCapabilityError} of MCP 2026-07-28 carries
 * {@code data.requiredCapabilities}, a {@code ClientCapabilities} object ({@code {"sampling": {}}}). Found by the
 * conformance suite's {@code sep-2575-server-rejects-undeclared-capability} at {@code /mcp/{serverId}}.
 *
 * <p>"resource not found" ({@code -32002} before 2026-07-28, {@code -32602} on it) SHOULD carry the URI in
 * {@code data.uri}. The gateway adds the URI the caller asked for, in the caller's form, and nothing else. Found by
 * the suite's {@code sep-2164-resource-not-found:sep-2164-data-uri} at {@code /mcp/{serverId}}.
 */
class McpUpstreamErrorDataTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        McpServerRepository repo = mock(McpServerRepository.class);
        gateway = mock(McpGatewayService.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        when(repo.findByWorkspaceId("ws-1")).thenReturn(List.of(McpServer.builder().id("ev-row").serverId("ev")
                .workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .toolCatalog(List.of(McpToolDefinition.builder().name("test_missing_capability")
                        .inputSchema(Map.of("type", "object")).build()))
                .build()));
        handler = new DvaraNativeMcpHandler(repo, gateway, guardrail, JSON, mock(VirtualMcpResolver.class), "9.9.9");
    }

    /** The response the upstream connector gives when the server answered with a JSON-RPC error, as it builds it. */
    private static McpResponse serverAnswered(int code, String message, Object data) {
        Map<String, Object> upstream = new LinkedHashMap<>();
        upstream.put("code", code);
        upstream.put("message", message);
        if (data != null) {
            upstream.put("data", data);
        }
        boolean callersMistake = code == -32600 || code == -32601 || code == -32602;
        String dvaraCode = callersMistake ? "mcp_upstream_rejected" : "mcp_upstream_error";
        return McpResponse.builder().httpStatus(callersMistake ? 400 : 502)
                .body(Map.of("error", Map.of("message", "The MCP server answered with an error: " + message,
                        "type", "mcp_error", "code", dvaraCode,
                        NativeMcpUpstreamConnector.UPSTREAM_ERROR, upstream)))
                .errorCode(dvaraCode).errorMessage("The MCP server answered with an error: " + message)
                .build();
    }

    /** A request on {@code /mcp/{server}}, or on {@code /mcp} when {@code server} is null, on 2026-07-28. */
    private McpSchema.JSONRPCResponse.JSONRPCError call(String server, String method, Map<String, Object> params) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1");
        ctx.put(DvaraNativeMcpHandler.API_KEY_KEY, "gw_key");
        ctx.put(DvaraNativeMcpHandler.TRACE_KEY, "trace-1");
        if (server != null) {
            ctx.put(DvaraNativeMcpHandler.SERVER_KEY, server);
        }
        JSONRPCResponse response = handler.handleRequest(McpTransportContext.create(ctx),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 1, params)).block();
        assertThat(response.error()).as("refused").isNotNull();
        return response.error();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(McpSchema.JSONRPCResponse.JSONRPCError error) {
        return JSON.convertValue(error.data(), Map.class);
    }

    private static final Map<String, Object> SAMPLING = Map.of("requiredCapabilities", Map.of("sampling", Map.of()));

    @ParameterizedTest(name = "on {0}")
    @NullSource
    @ValueSource(strings = "ev")
    void missingCapability_requiredCapabilitiesIsTheSchemasClientCapabilitiesObject(String address) {
        when(gateway.execute(any())).thenReturn(
                serverAnswered(-32021, "MissingRequiredClientCapabilityError", SAMPLING));

        var error = call(address, "tools/call", Map.of(
                "name", address == null ? "ev__test_missing_capability" : "test_missing_capability",
                "arguments", Map.of()));

        assertThat(error.code()).isEqualTo(-32021);
        Map<String, Object> data = data(error);
        assertThat(data.get("requiredCapabilities"))
                .as("data.requiredCapabilities is a ClientCapabilities object naming sampling")
                .isEqualTo(Map.of("sampling", Map.of()));
        assertThat(data).as("the gateway's fields and the server's data stay")
                .containsEntry("dvara_code", "mcp_upstream_error")
                .containsEntry("trace_id", "trace-1")
                .containsEntry("upstream_data", SAMPLING);
    }

    /** A list of names, not the schema's shape, is given in the schema's shape. */
    @Test
    void missingCapability_aListOfNamesIsGivenAsAnObject() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32021, "missing",
                Map.of("requiredCapabilities", List.of("sampling", "elicitation"))));

        var error = call("ev", "tools/call", Map.of("name", "test_missing_capability", "arguments", Map.of()));

        assertThat(data(error).get("requiredCapabilities"))
                .isEqualTo(Map.of("sampling", Map.of(), "elicitation", Map.of()));
    }

    /** Nothing is invented: no capabilities named, none given. */
    @Test
    void missingCapability_withNoCapabilitiesNamed_hasNoRequiredCapabilities() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32021, "missing", null));
        assertThat(data(call("ev", "tools/call", Map.of("name", "test_missing_capability", "arguments", Map.of()))))
                .doesNotContainKey("requiredCapabilities");

        when(gateway.execute(any())).thenReturn(serverAnswered(-32021, "missing",
                Map.of("requiredCapabilities", "sampling")));
        assertThat(data(call("ev", "tools/call", Map.of("name", "test_missing_capability", "arguments", Map.of()))))
                .doesNotContainKey("requiredCapabilities");
    }

    /** Only -32021 defines requiredCapabilities; another error's data stays in upstream_data alone. */
    @Test
    void anotherError_isPassedOnAsBefore() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32603, "boom", SAMPLING));

        var error = call("ev", "tools/call", Map.of("name", "test_missing_capability", "arguments", Map.of()));

        assertThat(error.code()).isEqualTo(-32603);
        assertThat(data(error)).doesNotContainKey("requiredCapabilities").containsEntry("upstream_data", SAMPLING);
    }

    private static final String UNKNOWN = "test://nonexistent-resource-for-conformance-testing";

    /** The URI as the caller wrote it on each address. */
    private static String readUri(String address) {
        return address == null ? "dvara-mcp://ev/" + UNKNOWN : UNKNOWN;
    }

    @ParameterizedTest(name = "on {0}")
    @NullSource
    @ValueSource(strings = "ev")
    void resourceNotFound_withNoData_carriesTheUriTheCallerAskedFor(String address) {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32602, "Resource not found", null));

        var error = call(address, "resources/read", Map.of("uri", readUri(address)));

        assertThat(error.code()).isEqualTo(-32602);
        Map<String, Object> data = data(error);
        assertThat(data).containsEntry("uri", readUri(address))
                .as("the gateway's fields stay").containsEntry("dvara_code", "mcp_upstream_rejected")
                .as("nothing invented").doesNotContainKey("upstream_data");
        assertThat(data.keySet()).containsExactlyInAnyOrder("dvara_code", "http_status", "trace_id", "uri");
    }

    /** Before 2026-07-28 the code is -32002; it is passed on as it came, with the URI. */
    @Test
    void resourceNotFound_legacyCode_carriesTheUri() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32002, "Resource not found", null));

        var error = call("ev", "resources/read", Map.of("uri", UNKNOWN));

        assertThat(error.code()).isEqualTo(-32002);
        assertThat(data(error)).containsEntry("uri", UNKNOWN);
    }

    /** The server's own data.uri names its own URI; the caller gets its own, and the server's stays in upstream_data. */
    @Test
    void resourceNotFound_withTheServersUri_givesTheCallersFormOnMcp() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32602, "Resource not found", Map.of("uri", UNKNOWN)));

        Map<String, Object> data = data(call(null, "resources/read", Map.of("uri", readUri(null))));

        assertThat(data).containsEntry("uri", readUri(null)).containsEntry("upstream_data", Map.of("uri", UNKNOWN));
    }

    /** Another error on a read, and the gateway's own refusal of one, get no URI. */
    @Test
    void otherReadFailures_carryNoUri() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32603, "boom", null));
        assertThat(data(call("ev", "resources/read", Map.of("uri", UNKNOWN)))).doesNotContainKey("uri");

        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(403)
                .errorCode("mcp_policy_denied").errorMessage("denied").build());
        assertThat(data(call("ev", "resources/read", Map.of("uri", UNKNOWN)))).doesNotContainKey("uri");
    }

    /** A tool call's -32602 is not about a resource: no URI. */
    @Test
    void aToolCallsInvalidParams_carriesNoUri() {
        when(gateway.execute(any())).thenReturn(serverAnswered(-32602, "bad", null));
        assertThat(data(call("ev", "tools/call", Map.of("name", "test_missing_capability", "arguments", Map.of()))))
                .doesNotContainKey("uri");
    }
}
