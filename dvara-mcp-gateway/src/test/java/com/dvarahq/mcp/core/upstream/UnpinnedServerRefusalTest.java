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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerPins;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.McpToolSyncAutoConfiguration;
import com.dvarahq.mcp.core.filter.McpRoutingFilter;
import com.dvarahq.mcp.core.sync.McpUnpinnedServerSettings;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A workspace that refuses unpinned MCP servers ({@value McpUnpinnedServerSettings#KEY}) gets no unpinned server
 * started or connected to: not for a call, a tool list, a probe or a tool sync. A STDIO server here runs
 * {@link StatelessStdioStub}, which writes {@code START <pid>} to its log first, so an empty log proves that no
 * process was started.
 */
class UnpinnedServerRefusalTest {

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector();
    private final List<Path> logs = new ArrayList<>();

    @AfterEach
    void stop() throws Exception {
        connector.evictAll();
        for (Path log : logs) {
            Files.deleteIfExists(log);
        }
    }

    // --- what counts as pinned --------------------------------------------------------------------------------------

    @Test
    void anHttpServerIsPinnedByItsTlsKeyOnly() {
        McpServer http = McpServer.builder().serverId("h").transport(McpTransport.STREAMABLE_HTTP).build();
        assertThat(UnpinnedServerRefusal.unpinnedReason(http)).isEqualTo("no TLS key is pinned");
        http.setPins(McpServerPins.builder().tlsKeySha256("abc=").build());
        assertThat(UnpinnedServerRefusal.unpinnedReason(http)).isNull();
    }

    @Test
    void aRestServerCannotBePinned() {
        assertThat(UnpinnedServerRefusal.unpinnedReason(McpServer.builder().transport(McpTransport.REST).build()))
                .contains("cannot be pinned");
        assertThat(UnpinnedServerRefusal.unpinnedReason(McpServer.builder().transport(null).build()))
                .contains("cannot be pinned");
    }

    @Test
    void aStdioServerWithNoPinSaysWhy() {
        McpServer stdio = McpServer.builder().transport(McpTransport.STDIO).command("npx").args(List.of("pkg"))
                .pins(McpServerPins.builder().stdioUnpinned("npx with no exact version").build()).build();
        assertThat(UnpinnedServerRefusal.unpinnedReason(stdio)).isEqualTo("npx with no exact version");
        stdio.setPins(null);
        assertThat(UnpinnedServerRefusal.unpinnedReason(stdio)).isEqualTo("no pin is held for its command");
    }

    // --- the workspace decides --------------------------------------------------------------------------------------

    @Test
    void offOrUnsetRefusesNothing() {
        McpServer rest = McpServer.builder().serverId("r").workspaceId("ws-1").transport(McpTransport.REST).build();
        assertThat(new UnpinnedServerRefusal(workspaces(null)).refuses(rest)).isNull();
        assertThat(new UnpinnedServerRefusal(workspaces("false")).refuses(rest)).isNull();
        assertThat(new UnpinnedServerRefusal(null).refuses(rest)).isNull();
    }

    @Test
    void onRefusesAnUnpinnedServerAndNotAPinnedOne() {
        UnpinnedServerRefusal refusal = new UnpinnedServerRefusal(workspaces("true"));
        McpServer http = McpServer.builder().serverId("h").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).build();
        assertThat(refusal.refuses(http)).isEqualTo("no TLS key is pinned");
        http.setPins(McpServerPins.builder().tlsKeySha256("abc=").build());
        assertThat(refusal.refuses(http)).isNull();
    }

    /** Settings that cannot be read refuse an unpinned server rather than run it. */
    @Test
    void unreadableSettingsRefuse() {
        WorkspaceRepository broken = mock(WorkspaceRepository.class);
        when(broken.findById("ws-1")).thenThrow(new IllegalStateException("down"));
        McpServer rest = McpServer.builder().serverId("r").workspaceId("ws-1").transport(McpTransport.REST).build();
        assertThat(new UnpinnedServerRefusal(broken).refuses(rest)).isNotNull();
    }

    // --- nothing starts ---------------------------------------------------------------------------------------------

    @Test
    void aToolCallToAnUnpinnedStdioServerIsRefusedAndStartsNoProcess() throws Exception {
        connector.setUnpinnedRefusal(new UnpinnedServerRefusal(workspaces("true")));
        McpServer server = stdioServer();

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo(UnpinnedServerRefusal.CODE);
        assertThat(response.getErrorMessage()).contains(McpUnpinnedServerSettings.KEY).contains("'stdio'");
        assertThat(connector.ping(server, null)).isFalse();
        assertThatThrownBy(() -> connector.listToolsWithCacheHints(server, null))
                .satisfies(e -> assertThat(UnpinnedServerRefusal.Refused.find(e)).isNotNull());
        assertThat(starts(server)).as("no STDIO process was started").isZero();
    }

    /**
     * A sync pins a STDIO command it can pin before it asks, so such a server is synced and started. The stub runs
     * from a script, which a gateway pins by the script's hash; {@code java -cp} names a class path, which cannot be.
     */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void aSyncPinsWhatItCanAndThenStarts() throws Exception {
        connector.setUnpinnedRefusal(new UnpinnedServerRefusal(workspaces("true")));
        McpServer server = scriptServer();

        syncService().syncTools(server);

        assertThat(UnpinnedServerRefusal.unpinnedReason(server)).isNull();
        assertThat(starts(server)).isEqualTo(1);
    }

    @Test
    void aSyncOfAServerThatCannotBePinnedIsRefused() {
        connector.setUnpinnedRefusal(new UnpinnedServerRefusal(workspaces("true")));
        McpServer rest = McpServer.builder().serverId("r").workspaceId("ws-1").transport(McpTransport.REST)
                .url("http://127.0.0.1:9").status(McpServerStatus.ACTIVE).build();

        assertThatThrownBy(() -> syncService().syncTools(rest))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo(UnpinnedServerRefusal.SYNC_CODE))
                .hasMessageContaining(McpUnpinnedServerSettings.KEY);
    }

    /** The routing step refuses before any connector is chosen, and records the gateway's decision as a DENY. */
    @Test
    void theRoutingStepRefusesAndRecordsADeny() {
        connector.setUnpinnedRefusal(new UnpinnedServerRefusal(workspaces("true")));
        RestMcpUpstreamConnector rest = mock(RestMcpUpstreamConnector.class);
        RestBridgeUpstreamConnector bridge = mock(RestBridgeUpstreamConnector.class);
        McpRoutingFilter filter = new McpRoutingFilter(rest, connector, bridge, ObservationRegistry.NOOP);
        McpServer server = McpServer.builder().serverId("r").workspaceId("ws-1").transport(McpTransport.REST)
                .url("http://127.0.0.1:9").status(McpServerStatus.ACTIVE).build();
        McpRequest request = toolCall(server);

        McpResponse response = filter.filter(request, mock(McpFilterChain.class));

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo(UnpinnedServerRefusal.CODE);
        assertThat(request.getPolicyDecision()).isEqualTo("DENY");
        verifyNoInteractions(rest, bridge);
    }

    // --- helpers ----------------------------------------------------------------------------------------------------

    private static WorkspaceRepository workspaces(String value) {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        Map<String, Object> metadata = value == null ? Map.of() : Map.of(McpUnpinnedServerSettings.KEY, value);
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder().id("ws-1").name("w")
                .metadata(metadata).build()));
        return workspaces;
    }

    private com.dvarahq.mcp.core.sync.DefaultMcpToolSyncService syncService() {
        StaticListableBeanFactory none = new StaticListableBeanFactory();
        return (com.dvarahq.mcp.core.sync.DefaultMcpToolSyncService) new McpToolSyncAutoConfiguration()
                .mcpToolSyncService(RestClient.builder(), mock(OpenApiToolSynthesizer.class), connector,
                        none.getBeanProvider(com.dvarahq.core.secret.SecretProvider.class),
                        none.getBeanProvider(com.dvarahq.mcp.core.sync.ToolPoisoningScanner.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver.class),
                        none.getBeanProvider(com.dvarahq.core.audit.AuditWriter.class),
                        java.time.LocalDate.of(2027, 7, 28), 4_194_304,
                        none.getBeanProvider(com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.class),
                        List.of(), none.getBeanProvider(WorkspaceRepository.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerRepository.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsGatewayCredentials.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsClockSkew.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpCatalogPull.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpNewToolHold.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerQuarantine.class));
    }

    private McpServer stdioServer() throws Exception {
        Path log = Files.createTempFile("unpinned-", ".log");
        logs.add(log);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return McpServer.builder().id("row-stdio-" + log.getFileName()).serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).status(McpServerStatus.ACTIVE).command(javaBin)
                .args(List.of("-cp", System.getProperty("java.class.path"), StatelessStdioStub.class.getName(),
                        "modern", log.toString()))
                .build();
    }

    private McpServer scriptServer() throws Exception {
        McpServer java = stdioServer();
        Path script = Files.createTempFile("unpinned-", ".sh");
        logs.add(script);
        StringBuilder line = new StringBuilder("#!/bin/sh\nexec '").append(java.getCommand()).append("'");
        for (String arg : java.getArgs()) {
            line.append(" '").append(arg).append("'");
        }
        Files.writeString(script, line.append("\n").toString());
        script.toFile().setExecutable(true);
        return java.toBuilder().command(script.toString()).args(List.of()).build();
    }

    private static McpRequest toolCall(McpServer server) {
        return McpRequest.builder().workspaceId("ws-1").serverId(server.getServerId()).operation("tools/call")
                .toolName("echo").body(new LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .resolvedServer(server).build();
    }

    private long starts(McpServer server) throws Exception {
        Path log = server.getArgs().isEmpty() ? logs.get(logs.size() - 2) : Path.of(server.getArgs().get(4));
        return Files.readAllLines(log).stream().filter(l -> l.startsWith("START ")).count();
    }
}
