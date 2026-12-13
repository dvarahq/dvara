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
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.mcp.core.apps.McpAppLimits;
import com.dvarahq.mcp.core.apps.McpAppRules;
import com.dvarahq.mcp.core.apps.McpApps;
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code tools/list} gives a tool's MCP Apps metadata only to a caller with the extension in use, and leaves an
 * app-only tool out for every other caller; {@code resources/read} takes a template URI in the form a tool gave it.
 */
class NativeMcpAppsHandlerTest {

    private static final McpTransportContext CTX = McpTransportContext.create(Map.of(
            DvaraNativeMcpHandler.WORKSPACE_KEY, "ws-1", DvaraNativeMcpHandler.TRACE_KEY, "t-1"));
    private static final String TEMPLATE = "ui://weather/dashboard";
    private static final String GATEWAY_TEMPLATE = "ui://dvara-mcp/weather/weather/dashboard";

    private McpGatewayService gateway;
    private McpServer weather;
    private DvaraNativeMcpHandler handler;

    @BeforeEach
    void setUp() {
        weather = McpServer.builder().serverId("weather").workspaceId("ws-1").status(McpServerStatus.ACTIVE)
                .declaredExtensions(Map.of(McpApps.EXTENSION_ID, Map.of()))
                .toolCatalog(List.of(
                        McpToolDefinition.builder().name("forecast").description("Forecast")
                                .inputSchema(Map.of("type", "object"))
                                .ui(Map.of("resourceUri", TEMPLATE)).uiResourceHash("sha256:x").build(),
                        McpToolDefinition.builder().name("refresh").description("Refresh the dashboard")
                                .inputSchema(Map.of("type", "object"))
                                .ui(Map.of("resourceUri", TEMPLATE, "visibility", List.of("app"))).build(),
                        McpToolDefinition.builder().name("plain").description("Plain tool")
                                .inputSchema(Map.of("type", "object")).build()))
                .build();
        McpServerRepository repo = mock(McpServerRepository.class);
        when(repo.findByWorkspaceId("ws-1")).thenReturn(List.of(weather));
        GuardrailDetector guardrail = mock(GuardrailDetector.class);
        when(guardrail.scan(anyString(), any())).thenReturn(GuardrailScanResult.EMPTY);
        gateway = mock(McpGatewayService.class);
        handler = new DvaraNativeMcpHandler(repo, gateway, guardrail, new JacksonMcpJsonMapperSupplier().get(),
                mock(VirtualMcpResolver.class));
        McpExtensionGovernor governor = new McpExtensionGovernor(McpExtensionAllowList.parse(McpApps.EXTENSION_ID),
                null, null, Set.of(), Clock.systemUTC());
        governor.setRelays(new McpExtensionRelays(List.of(McpApps.RELAY)));
        handler.setExtensionGovernor(governor);
    }

    private static Map<String, Object> params(boolean apps, Map<String, Object> rest) {
        Map<String, Object> params = new LinkedHashMap<>(rest);
        params.put("_meta", Map.of("io.modelcontextprotocol/clientCapabilities", apps
                ? Map.of("extensions", Map.of(McpApps.EXTENSION_ID, McpApps.SYNC_SETTINGS)) : Map.of()));
        return params;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> listed(boolean apps) {
        JSONRPCResponse response = handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION,
                "tools/list", 1, params(apps, Map.of()))).block();
        assertThat(response.error()).isNull();
        Map<String, Object> result = new JacksonMcpJsonMapperSupplier().get().convertValue(response.result(), Map.class);
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Object t : (List<Object>) result.get("tools")) {
            Map<String, Object> tool = (Map<String, Object>) t;
            byName.put((String) tool.get("name"), tool);
        }
        return byName;
    }

    @Test
    void aCallerWithAppsSeesEachToolsUiWithTheTemplateNamedForItsServer() {
        Map<String, Map<String, Object>> tools = listed(true);

        assertThat(tools).containsOnlyKeys("weather__forecast", "weather__refresh", "weather__plain");
        assertThat(tools.get("weather__forecast").get("_meta"))
                .isEqualTo(Map.of("ui", Map.of("resourceUri", GATEWAY_TEMPLATE)));
        assertThat(tools.get("weather__refresh").get("_meta"))
                .isEqualTo(Map.of("ui", Map.of("resourceUri", GATEWAY_TEMPLATE, "visibility", List.of("app"))));
        assertThat(tools.get("weather__plain")).doesNotContainKey("_meta");
    }

    @Test
    void aCallerWithoutAppsSeesNoUiAndNoAppOnlyTool() {
        Map<String, Map<String, Object>> tools = listed(false);

        assertThat(tools).containsOnlyKeys("weather__forecast", "weather__plain");
        assertThat(tools.get("weather__forecast")).doesNotContainKey("_meta");
    }

    /** The workspace's rules, read by the handler on tools/list. */
    private void withRules(String rules) {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder().id("ws-1")
                .metadata(Map.of(McpAppRules.KEY, rules)).build()));
        handler.setAppLimits(new McpAppLimits(List.of(), List.of(), 1_048_576, workspaces));
    }

    @Test
    void aToolRuleTakesAppsFromThatToolOnlyAndItStaysListedAsText() {
        withRules("allow weather\ndeny weather/forecast");

        Map<String, Map<String, Object>> tools = listed(true);

        assertThat(tools).containsOnlyKeys("weather__forecast", "weather__refresh", "weather__plain");
        assertThat(tools.get("weather__forecast")).doesNotContainKey("_meta");
        assertThat(tools.get("weather__refresh").get("_meta"))
                .isEqualTo(Map.of("ui", Map.of("resourceUri", GATEWAY_TEMPLATE, "visibility", List.of("app"))));
    }

    @Test
    void aServerRuleLeavesOutItsAppOnlyToolsAsForACallerWithoutApps() {
        withRules("deny weather");

        Map<String, Map<String, Object>> tools = listed(true);

        assertThat(tools).containsOnlyKeys("weather__forecast", "weather__plain");
        assertThat(tools.get("weather__forecast")).doesNotContainKey("_meta");
    }

    @Test
    void aServerThatDoesNotDeclareAppsGivesNoUiEvenToACallerWithApps() {
        weather.setDeclaredExtensions(Map.of());

        Map<String, Map<String, Object>> tools = listed(true);

        assertThat(tools).containsOnlyKeys("weather__forecast", "weather__plain");
        assertThat(tools.get("weather__forecast")).doesNotContainKey("_meta");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aTemplateIsReadFromTheServerItsUriNamesAndKeepsThatForm() {
        when(gateway.execute(any())).thenReturn(McpResponse.builder().httpStatus(200).body(Map.of("contents",
                List.of(Map.of("uri", TEMPLATE, "mimeType", McpApps.MIME_TYPE, "text", "<html></html>")))).build());

        JSONRPCResponse response = handler.handleRequest(CTX, new JSONRPCRequest(McpSchema.JSONRPC_VERSION,
                "resources/read", 2, params(true, Map.of("uri", GATEWAY_TEMPLATE)))).block();

        ArgumentCaptor<McpRequest> sent = ArgumentCaptor.forClass(McpRequest.class);
        verify(gateway).execute(sent.capture());
        assertThat(sent.getValue().getServerId()).isEqualTo("weather");
        assertThat(sent.getValue().getBody()).containsEntry("uri", TEMPLATE);
        assertThat(sent.getValue().getGrantedExtensions()).containsKey(McpApps.EXTENSION_ID);
        assertThat(response.error()).isNull();
        Map<String, Object> result = (Map<String, Object>) response.result();
        assertThat(((Map<String, Object>) ((List<?>) result.get("contents")).get(0)).get("uri"))
                .isEqualTo(GATEWAY_TEMPLATE);
    }
}
