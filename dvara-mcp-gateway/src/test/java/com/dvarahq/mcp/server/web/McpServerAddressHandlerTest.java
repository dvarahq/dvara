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
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A server's own address ({@code /mcp/{serverId}}, {@link DvaraNativeMcpHandler#SERVER_KEY} in the context):
 * only that server's tools, prompts and resources are listed, under their own names, and a call by its own name goes
 * through the same governed chain ({@link McpGatewayService}) as the {@code /mcp} call {@code serverId__name}.
 */
class McpServerAddressHandlerTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private McpGatewayService gateway;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        McpServerRepository repo = mock(McpServerRepository.class);
        gateway = mock(McpGatewayService.class);
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        when(repo.findByWorkspaceId("ws-1")).thenReturn(List.of(
                server("github", "search", "create_issue"), server("docs", "search")));
        handler = new DvaraNativeMcpHandler(repo, gateway, guardrail, JSON, mock(VirtualMcpResolver.class), "9.9.9");
    }

    private static McpServer server(String serverId, String... tools) {
        return McpServer.builder().id(serverId + "-row").serverId(serverId).workspaceId("ws-1")
                .status(McpServerStatus.ACTIVE)
                .toolCatalog(java.util.Arrays.stream(tools).map(t -> McpToolDefinition.builder().name(t)
                        .description("the " + t + " tool").inputSchema(Map.of("type", "object")).build()).toList())
                .build();
    }

    /** A request as it arrives on {@code /mcp/{server}}, or on {@code /mcp} when {@code server} is null. */
    private JSONRPCResponse call(String server, String method, Object params) {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1");
        ctx.put(DvaraNativeMcpHandler.API_KEY_KEY, "gw_key");
        ctx.put(DvaraNativeMcpHandler.TRACE_KEY, "trace-1");
        if (server != null) {
            ctx.put(DvaraNativeMcpHandler.SERVER_KEY, server);
        }
        return handler.handleRequest(McpTransportContext.create(ctx),
                new JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 1, params)).block();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(JSONRPCResponse response) {
        assertThat(response.error()).as("served, not refused").isNull();
        return JSON.convertValue(response.result(), Map.class);
    }

    private static List<Object> values(Map<String, Object> result, String list, String field) {
        return ((List<?>) result.get(list)).stream().map(e -> (Object) ((Map<?, ?>) e).get(field)).toList();
    }

    private static McpResponse ok(Map<String, Object> body) {
        return McpResponse.builder().httpStatus(200).body(body).build();
    }

    private void answer(String serverId, String operation, McpResponse response) {
        when(gateway.execute(argThat(r -> r != null && serverId.equals(r.getServerId())
                && operation.equals(r.getOperation())))).thenReturn(response);
    }

    private McpRequest onlyGovernedRequest() {
        ArgumentCaptor<McpRequest> captor = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(captor.capture());
        return captor.getValue();
    }

    @Test
    void toolsList_isThatServersToolsUnderTheirOwnNames() {
        assertThat(values(result(call("github", "tools/list", Map.of())), "tools", "name"))
                .containsExactly("search", "create_issue");
        assertThat(values(result(call(null, "tools/list", Map.of())), "tools", "name"))
                .as("/mcp is unchanged").containsExactly("github__search", "github__create_issue", "docs__search");
    }

    /** The same call by its own name is the same governed request as the /mcp call github__search. */
    @Test
    void toolsCall_byItsOwnName_isTheSameGovernedRequestAsOnMcp() {
        answer("github", "tools/call", ok(Map.of("content", List.of(Map.of("type", "text", "text", "found")))));

        Map<String, Object> result = result(call("github", "tools/call",
                Map.of("name", "search", "arguments", Map.of("q", "x"))));

        McpRequest governed = onlyGovernedRequest();
        assertThat(governed.getServerId()).isEqualTo("github");
        assertThat(governed.getToolName()).isEqualTo("search");
        assertThat(governed.getApiKey()).isEqualTo("gw_key");
        assertThat(governed.getWorkspaceId()).isEqualTo("ws-1");
        assertThat(result.toString()).contains("found");
    }

    /** A name that holds the separator is still the server's own: it is never read as another server's. */
    @Test
    void toolsCall_aNameThatLooksNamespacedStaysOnThisServer() {
        answer("github", "tools/call", ok(Map.of("content", List.of())));

        call("github", "tools/call", Map.of("name", "docs__search", "arguments", Map.of()));

        McpRequest governed = onlyGovernedRequest();
        assertThat(governed.getServerId()).isEqualTo("github");
        assertThat(governed.getToolName()).isEqualTo("docs__search");
    }

    @Test
    void lists_askOnlyThatServer_andKeepItsOwnNamesAndUris() {
        answer("github", "prompts/list", ok(Map.of("prompts", List.of(Map.of("name", "review")))));
        answer("github", "resources/list", ok(Map.of("resources", List.of(
                Map.of("uri", "file:///readme.md", "name", "readme")))));

        assertThat(values(result(call("github", "prompts/list", Map.of())), "prompts", "name"))
                .containsExactly("review");
        assertThat(values(result(call("github", "resources/list", Map.of())), "resources", "uri"))
                .containsExactly("file:///readme.md");
        verify(gateway, never()).execute(argThat(r -> r != null && "docs".equals(r.getServerId())));
    }

    @Test
    void resourcesRead_byItsOwnUri_givesItsOwnUriBack() {
        answer("github", "resources/read", ok(Map.of("contents", List.of(
                Map.of("uri", "file:///readme.md", "text", "hello")))));

        Map<String, Object> result = result(call("github", "resources/read", Map.of("uri", "file:///readme.md")));

        McpRequest governed = onlyGovernedRequest();
        assertThat(governed.getServerId()).isEqualTo("github");
        assertThat(governed.getBody()).isEqualTo(Map.of("uri", "file:///readme.md"));
        assertThat(values(result, "contents", "uri")).containsExactly("file:///readme.md");
    }

    @Test
    void promptsGet_andCompletion_byOwnNames_goToThatServer() {
        answer("github", "prompts/get", ok(Map.of("messages", List.of())));
        result(call("github", "prompts/get", Map.of("name", "review")));
        McpRequest prompt = onlyGovernedRequest();
        assertThat(prompt.getServerId()).isEqualTo("github");
        assertThat(prompt.getBody()).containsEntry("name", "review");
    }

    @Test
    void completion_byAnOwnTemplateUri_goesToThatServer() {
        answer("github", "completion/complete", ok(Map.of("completion", Map.of("values", List.of("octo")))));

        result(call("github", "completion/complete", Map.of(
                "ref", Map.of("type", "ref/resource", "uri", "repo://{owner}/{name}"),
                "argument", Map.of("name", "owner", "value", "oc"))));

        McpRequest governed = onlyGovernedRequest();
        assertThat(governed.getServerId()).isEqualTo("github");
        assertThat(governed.getBody().get("ref")).isEqualTo(Map.of("type", "ref/resource",
                "uri", "repo://{owner}/{name}"));
    }
}
