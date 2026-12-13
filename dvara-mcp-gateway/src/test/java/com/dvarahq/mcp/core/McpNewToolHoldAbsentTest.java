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
package com.dvarahq.mcp.core;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpNewToolHold;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpToolSyncService;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.sync.McpNewToolHoldSettings;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The new-tool hold is an add-on, which this module does not carry. The sync service the plane builds without it must not pin a new tool that the workspace wants reviewed:
 * the sync fails and the server keeps the tools it had. With a hold installed, the plane uses it; the add-on's own
 * tests cover that side.
 */
class McpNewToolHoldAbsentTest {

    private final NativeMcpUpstreamConnector connector = mock(NativeMcpUpstreamConnector.class);

    @Test
    void theAddOnIsNotOnThePlanesClassPath() {
        assertThatThrownBy(() -> Class.forName("com.dvarahq.mcp.core.sync.NewToolHoldGuard"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void withNoHoldInstalledTheShippedSyncFailsOnANewToolOfAHoldingWorkspace() {
        McpToolSyncService service = service(null);
        McpServer server = syncedOnceWith("getThing");
        listing("getThing", "deleteAll");

        assertThatThrownBy(() -> service.syncTools(server))
                .isInstanceOf(GatewayException.class)
                .hasFieldOrPropertyWithValue("code", "MCP_TOOL_SYNC_FAILED")
                .hasMessageContaining("[deleteAll]")
                .hasMessageContaining("no new-tool hold installed");
        assertThat(server.getToolCatalog()).extracting(McpToolDefinition::getName).containsExactly("getThing");
    }

    @Test
    void anInstalledHoldIsTheOneTheSyncUses() {
        List<String> asked = new ArrayList<>();
        McpNewToolHold hold = (server, fresh) -> {
            fresh.removeIf(t -> t.getName().equals("deleteAll"));
            asked.add(server.getServerId());
            return List.of("deleteAll");
        };
        McpToolSyncService service = service(hold);
        McpServer server = syncedOnceWith("getThing");
        listing("getThing", "deleteAll");

        assertThat(service.syncTools(server)).extracting(McpToolDefinition::getName).containsExactly("getThing");
        assertThat(asked).containsExactly("accounts");
    }

    private McpServer syncedOnceWith(String tool) {
        return McpServer.builder().id("row-1").serverId("accounts").workspaceId("ws-1")
                .transport(McpTransport.STDIO).status(McpServerStatus.ACTIVE)
                .toolCatalog(new ArrayList<>(List.of(McpToolDefinition.builder().name(tool)
                        .description(tool).inputSchema(Map.of("type", "object")).build())))
                .lastToolSync(Instant.now()).build();
    }

    private void listing(String... names) {
        List<McpSchema.Tool> tools = new ArrayList<>();
        for (String name : names) {
            tools.add(McpSchema.Tool.builder(name).description(name).build());
        }
        when(connector.listToolsWithCacheHints(any(), any())).thenReturn(new NativeMcpUpstreamConnector.ToolList(
                new McpSchema.ListToolsResult(tools, null), null, null));
    }

    private McpToolSyncService service(McpNewToolHold hold) {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder().id("ws-1").name("w")
                .metadata(Map.of(McpNewToolHoldSettings.KEY, "true")).build()));
        StaticListableBeanFactory none = new StaticListableBeanFactory();
        StaticListableBeanFactory holds = hold == null ? none : new StaticListableBeanFactory(Map.of("hold", hold));
        return new McpToolSyncAutoConfiguration().mcpToolSyncService(RestClient.builder(),
                mock(OpenApiToolSynthesizer.class), connector,
                none.getBeanProvider(com.dvarahq.core.secret.SecretProvider.class),
                none.getBeanProvider(com.dvarahq.mcp.core.sync.ToolPoisoningScanner.class),
                none.getBeanProvider(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver.class),
                none.getBeanProvider(com.dvarahq.core.audit.AuditWriter.class),
                java.time.LocalDate.of(2027, 7, 28), 4_194_304,
                none.getBeanProvider(com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.class),
                List.of(), new StaticListableBeanFactory(Map.of("workspaces", workspaces))
                        .getBeanProvider(WorkspaceRepository.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerRepository.class),
                none.getBeanProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient.class),
                none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsGatewayCredentials.class),
                none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsClockSkew.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpCatalogPull.class),
                holds.getBeanProvider(McpNewToolHold.class),
                new StaticListableBeanFactory().getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerQuarantine.class));
    }
}
