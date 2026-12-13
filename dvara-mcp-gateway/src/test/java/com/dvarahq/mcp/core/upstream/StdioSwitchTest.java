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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.McpToolSyncAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * With {@code dvara.mcp.stdio.enabled=false} the gateway starts no STDIO process. Each test points a STDIO
 * server at {@link StatelessStdioStub}, which writes {@code START <pid>} to its log as the first thing it does, so an
 * empty log proves that no process was started, not only that the call was refused.
 */
class StdioSwitchTest {

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector();
    private final List<Path> logs = new ArrayList<>();
    private ListAppender<ILoggingEvent> appender;

    @AfterEach
    void stop() throws Exception {
        connector.evictAll();
        for (Path log : logs) {
            Files.deleteIfExists(log);
        }
        if (appender != null) {
            ((Logger) LoggerFactory.getLogger(StdioSwitch.class)).detachAppender(appender);
        }
    }

    // --- switch off: nothing starts ---------------------------------------------------------------------------------

    /** A tool call is refused 403 mcp_stdio_disabled, with a sentence that names the setting; no process starts. */
    @ParameterizedTest
    @ValueSource(strings = {"modern", "legacy"})
    void aToolCallIsRefusedAndStartsNoProcess(String mode) throws Exception {
        connector.setStdioEnabled(false);
        McpServer server = server(mode);

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("mcp_stdio_disabled");
        assertThat(response.getErrorMessage()).contains("dvara.mcp.stdio.enabled=false").contains("'stdio'");
        assertThat(String.valueOf(response.getBody())).contains("mcp_stdio_disabled");
        assertThat(starts(server)).as("no STDIO process was started").isZero();
    }

    /**
     * The other ways a STDIO process starts, a tool list on either revision and a health probe, are refused where the
     * process's parameters are built, so none of them starts one either.
     */
    @ParameterizedTest
    @ValueSource(strings = {"modern", "legacy"})
    void aToolListAndAProbeStartNoProcess(String mode) throws Exception {
        connector.setStdioEnabled(false);
        McpServer server = server(mode);

        assertThatThrownBy(() -> connector.listToolsWithCacheHints(server, null))
                .satisfies(e -> assertThat(StdioSwitch.StdioDisabled.find(e)).isNotNull());
        assertThat(connector.ping(server, null)).isFalse();
        McpResponse list = connector.forward(McpRequest.builder().workspaceId("ws-1").serverId("stdio")
                .operation("tools/list").body(new LinkedHashMap<>()).resolvedServer(server).build());

        assertThat(list.getErrorCode()).isEqualTo("mcp_stdio_disabled");
        assertThat(starts(server)).as("no STDIO process was started").isZero();
    }

    /** A tool sync through the shipped sync service fails with MCP_STDIO_DISABLED and starts nothing. */
    @Test
    void aToolSyncIsRefusedAndStartsNoProcess() throws Exception {
        connector.setStdioEnabled(false);
        McpServer server = server("modern");

        assertThatThrownBy(() -> syncService().syncTools(server))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("MCP_STDIO_DISABLED"))
                .hasMessageContaining("dvara.mcp.stdio.enabled=false");
        assertThat(starts(server)).as("no STDIO process was started").isZero();
    }

    /** An HTTP server is not a STDIO server: the switch does not refuse it. */
    @Test
    void anHttpServerIsNotCovered() {
        assertThat(StdioSwitch.covers(McpServer.builder().transport(McpTransport.STREAMABLE_HTTP).build())).isFalse();
        assertThat(StdioSwitch.covers(McpServer.builder().transport(McpTransport.REST).build())).isFalse();
        assertThat(StdioSwitch.covers(McpServer.builder().transport(McpTransport.STDIO).build())).isTrue();
    }

    // --- switch on: as before ---------------------------------------------------------------------------------------

    /** On, the default, a STDIO server starts and answers as before. */
    @Test
    void onByDefaultTheCallWorks() throws Exception {
        assertThat(connector.stdioDisabled()).isFalse();
        McpServer server = server("modern");

        McpResponse response = connector.forward(toolCall(server));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(starts(server)).isEqualTo(1);
    }

    // --- the startup line -------------------------------------------------------------------------------------------

    @Test
    void onTheGatewayLogsOneWarnThatThereIsNoSandbox() {
        List<ILoggingEvent> events = captureStartup(true);

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().getLevel()).isEqualTo(Level.WARN);
        assertThat(events.getFirst().getFormattedMessage())
                .contains("STDIO MCP servers run inside the gateway with no sandbox")
                .contains("DVARA_MCP_STDIO_ENABLED=false");
    }

    @Test
    void offTheGatewaySaysSoOnceWithNoWarn() {
        List<ILoggingEvent> events = captureStartup(false);

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().getLevel()).isEqualTo(Level.INFO);
        assertThat(events.getFirst().getFormattedMessage()).contains("STDIO MCP servers are off")
                .contains("mcp_stdio_disabled");
    }

    // --- helpers ----------------------------------------------------------------------------------------------------

    private List<ILoggingEvent> captureStartup(boolean enabled) {
        appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(StdioSwitch.class)).addAppender(appender);
        StdioSwitch.logAtStartup(enabled);
        return appender.list;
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
                        List.of(), none.getBeanProvider(com.dvarahq.core.workspace.WorkspaceRepository.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerRepository.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsGatewayCredentials.class),
                        none.getBeanProvider(com.dvarahq.gateway.core.aws.AwsClockSkew.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpCatalogPull.class),
                none.getBeanProvider(com.dvarahq.gateway.core.mcp.McpNewToolHold.class),
                new StaticListableBeanFactory().getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerQuarantine.class));
    }

    private McpServer server(String mode) throws Exception {
        Path log = Files.createTempFile("stdio-switch-", ".log");
        logs.add(log);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return McpServer.builder().id("row-stdio-" + log.getFileName()).serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).status(McpServerStatus.ACTIVE).command(javaBin)
                .args(List.of("-cp", System.getProperty("java.class.path"), StatelessStdioStub.class.getName(), mode,
                        log.toString()))
                .build();
    }

    private static McpRequest toolCall(McpServer server) {
        return McpRequest.builder().workspaceId("ws-1").serverId("stdio").operation("tools/call").toolName("echo")
                .body(new LinkedHashMap<>(Map.of("name", "echo", "arguments", Map.of())))
                .resolvedServer(server).build();
    }

    private static long starts(McpServer server) throws Exception {
        Path log = Path.of(server.getArgs().get(4));
        return Files.readAllLines(log).stream().filter(l -> l.startsWith("START ")).count();
    }
}
