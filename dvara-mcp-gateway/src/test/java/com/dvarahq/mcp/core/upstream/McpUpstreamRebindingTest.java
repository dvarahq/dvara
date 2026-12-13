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

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerHealthResult;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.mcp.core.McpGatewayProperties;
import com.dvarahq.mcp.core.McpToolSyncAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Calls to a registered MCP server check the address they connect to. A server name that passed the URL check
 * when it was saved, but resolves to loopback, link-local or cloud metadata, the any-address or multicast for the call
 * itself (DNS rebinding), is refused before any connection: tool calls over Streamable HTTP and SSE, REST calls, and
 * the health check. The caller gets the plane's unreachable-server error, naming no address.
 */
class McpUpstreamRebindingTest {

    private ServerSocket listener;
    private final AtomicInteger connections = new AtomicInteger();
    private Thread acceptor;
    private NativeMcpUpstreamConnector connector;

    /** A loopback listener that counts connections; a refused call must never reach it. */
    @BeforeEach
    void listen() throws Exception {
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        listener.setSoTimeout(200);
        acceptor = Thread.ofVirtual().start(() -> {
            while (!listener.isClosed()) {
                try (var ignored = listener.accept()) {
                    connections.incrementAndGet();
                } catch (SocketTimeoutException again) {
                    // keep listening
                } catch (Exception closed) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void close() throws Exception {
        if (connector != null) {
            connector.evictAll();
        }
        listener.close();
        acceptor.join(1000);
    }

    private static RegisteredUpstreamEgress answering(String address) throws UnknownHostException {
        InetAddress resolved = InetAddress.getByName(address);
        return RegisteredUpstreamEgress.STANDARD.resolvedBy(host -> new InetAddress[] {resolved});
    }

    private static ObjectProvider<RegisteredUpstreamEgress> bean(RegisteredUpstreamEgress egress) {
        return new StaticListableBeanFactory(Map.of("egress", egress)).getBeanProvider(RegisteredUpstreamEgress.class);
    }

    private static ObjectProvider<RegisteredUpstreamEgress> noBean() {
        return new StaticListableBeanFactory().getBeanProvider(RegisteredUpstreamEgress.class);
    }

    private McpServer server(String host, McpTransport transport) {
        return McpServer.builder().id("row-1").serverId("rebind").workspaceId("ws-1").transport(transport)
                .url("http://" + host + ":" + listener.getLocalPort()).endpointPath("/mcp").build();
    }

    private static McpRequest call(McpServer server) {
        return McpRequest.builder().workspaceId("ws-1").serverId(server.getServerId()).operation("tools/call")
                .toolName("echo").body(Map.of("name", "echo", "arguments", Map.of()))
                .resolvedServer(server).build();
    }

    private static void assertRefused(McpResponse response) {
        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(response.getErrorMessage())
                .isEqualTo("MCP call failed: the connection to the MCP server was refused: its host name resolves to "
                        + "a private or reserved network address");
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "169.254.169.254", "100.100.100.200", "0.0.0.0", "::1", "fd00:ec2::254"})
    void aStreamableHttpCallToANameThatResolvesToAnAlwaysBlockedAddressIsRefused(String address) throws Exception {
        connector = new NativeMcpUpstreamConnector(null, answering(address));

        assertRefused(connector.forward(call(server("mcp.rebind.test", McpTransport.STREAMABLE_HTTP))));
        assertThat(connections).hasValue(0);
    }

    /**
     * The legacy SSE transport opens its event stream first. The refusal of that stream fails the call at
     * once, with the same reason as Streamable HTTP. Before, the SDK only logged it and the call waited out the SDK's
     * 20-second wait for the session, reported as a timeout.
     */
    @Test
    void anSseCallToANameThatResolvesToTheMetadataAddressIsRefusedAtOnce() throws Exception {
        connector = new NativeMcpUpstreamConnector(null, answering("169.254.169.254"));

        long started = System.nanoTime();
        McpResponse response = connector.forward(call(server("mcp.rebind.test", McpTransport.SSE)));

        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(5));
        assertRefused(response);
        assertThat(connections).hasValue(0);
    }

    /** The shipped connector (no bean, as in an application) refuses a literal loopback URL at connect time. */
    @Test
    void theShippedConnectorRefusesLoopback() {
        McpToolSyncAutoConfiguration config = new McpToolSyncAutoConfiguration();
        connector = config.nativeMcpUpstreamConnector(new StaticListableBeanFactory()
                .getBeanProvider(com.dvarahq.core.workspace.WorkspaceRepository.class), 4_194_304, 16_777_216, 120,
                noBean(),
                com.dvarahq.mcp.core.extension.McpExtensionRelays.NONE, new StaticListableBeanFactory()
                        .getBeanProvider(com.dvarahq.gateway.core.aws.AwsClockSkew.class), true);

        assertThat(connector.requestTimeout()).isEqualTo(java.time.Duration.ofSeconds(120));
        assertRefused(connector.forward(call(server("127.0.0.1", McpTransport.STREAMABLE_HTTP))));
        assertThat(connections).hasValue(0);
    }

    @Test
    void aRestCallToANameThatResolvesToTheMetadataAddressIsRefused() throws Exception {
        RestMcpUpstreamConnector rest = new McpGatewayAutoConfiguration().restMcpUpstreamConnector(RestClient.builder(),
                new McpGatewayProperties(), new StaticListableBeanFactory()
                        .getBeanProvider(com.dvarahq.core.workspace.WorkspaceRepository.class),
                bean(answering("169.254.169.254")), new StaticListableBeanFactory()
                        .getBeanProvider(com.dvarahq.gateway.core.aws.AwsClockSkew.class));

        McpResponse response = rest.forward(call(server("mcp.rebind.test", McpTransport.REST)));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(connections).hasValue(0);
    }

    @Test
    void theHealthCheckSaysTheAddressIsRefused_andConnectsNowhere() throws Exception {
        var checker = new McpToolSyncAutoConfiguration().mcpServerHealthChecker(RestClient.builder(),
                bean(answering("169.254.169.254")));

        McpServerHealthResult result = checker.checkHealth(server("mcp.rebind.test", McpTransport.STREAMABLE_HTTP));

        assertThat(result.reachable()).isFalse();
        assertThat(result.errorMessage()).isEqualTo("the connection to the MCP server was refused: its host name "
                + "resolves to a private or reserved network address");
        assertThat(connections).hasValue(0);
    }

    /** Control: private networks are allowed for registered servers, so a private answer is tried, not refused. */
    @Test
    void aPrivateAnswerIsTried_notRefused() throws Exception {
        EgressGuardedHttp http = answering("10.255.255.1").http()
                .connectTimeout(java.time.Duration.ofMillis(200)).readTimeout(java.time.Duration.ofMillis(200)).build();

        Throwable failure = org.assertj.core.api.Assertions.catchThrowable(() -> http.client().execute(
                new org.apache.hc.client5.http.classic.methods.HttpGet("http://mcp.rebind.test/mcp"),
                response -> response.getCode()));

        assertThat(EgressGuardedHttp.refused(failure)).as("tried, so it failed some other way: %s", failure).isFalse();
    }

    /** Control: a name that does not resolve keeps its own reason. */
    @Test
    void aNameThatDoesNotResolveIsNotCalledRefused() {
        connector = new NativeMcpUpstreamConnector(null, RegisteredUpstreamEgress.STANDARD.resolvedBy(host -> {
            throw new UnknownHostException(host);
        }));

        McpResponse response = connector.forward(call(server("mcp.rebind.test", McpTransport.STREAMABLE_HTTP)));

        assertThat(response.getErrorMessage()).isEqualTo("MCP call failed: the MCP server's host name could not be "
                + "resolved");
    }
}
