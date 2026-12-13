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
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.extension.McpExtensionRelay;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The native connector learns the extensions an upstream server declares, on 2026-07-28 from
 * {@code server/discover} and on a handshake revision from {@code initialize} (which the SDK drops), and declares to
 * the server, on each call, only the extensions granted to the caller that the server declares too. Each test runs
 * against a real HTTP server ({@link StatelessStubServer}).
 */
class NativeMcpUpstreamExtensionsTest {

    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();
    private static final String CHARTS = "com.example/charts";
    private static final Map<String, Object> CHARTS_DATA = Map.of(CHARTS, Map.of("chart", "bar"));

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private StatelessStubServer upstream;

    @AfterEach
    void stop() {
        connector.evictAll();
        if (upstream != null) {
            upstream.close();
        }
    }

    // --- what a server declares, as tool sync records it ---------------------------------------------------------------

    @Test
    void aStatelessServersExtensionsComeFromServerDiscover() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.extensions = Map.of(CHARTS, Map.of("version", "2"));

        NativeMcpUpstreamConnector.ToolList list = connector.listToolsWithCacheHints(server(), null);

        assertThat(list.extensions()).isEqualTo(Map.of(CHARTS, Map.of("version", "2")));
    }

    /** SDK 2.0.1 has no {@code extensions} on its capabilities; without the recording transport this is null. */
    @Test
    void aHandshakeServersExtensionsComeFromItsInitializeResult() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        upstream.extensions = Map.of(CHARTS, Map.of(), "io.modelcontextprotocol/ui", Map.of("x", 1));

        NativeMcpUpstreamConnector.ToolList list = connector.listToolsWithCacheHints(server(), null);

        assertThat(upstream.count("initialize")).isEqualTo(1);
        assertThat(list.extensions()).isEqualTo(Map.of(CHARTS, Map.of(), "io.modelcontextprotocol/ui", Map.of("x", 1)));
    }

    /** "Declared none" is recorded as empty, so it stays apart from "not known". */
    @Test
    void aServerThatDeclaresNoneIsRecordedAsEmpty() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));

        assertThat(connector.listToolsWithCacheHints(server(), null).extensions()).isEmpty();
    }

    // --- the identity a server reports, as tool sync pins it -----------------------------------------------------

    @Test
    void aStatelessServersIdentityComesFromItsResults() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.serverVersion = "1.2.0";

        assertThat(connector.listToolsWithCacheHints(server(), null).identity())
                .isEqualTo(com.dvarahq.gateway.core.mcp.McpServerIdentity.of("stub", "1.2.0"));

        upstream.serverVersion = "1.2.1";   // republished behind the same address, revision still kept
        assertThat(connector.listToolsWithCacheHints(server(), null).identity().getVersion())
                .as("heard at this sync, not when the revision was learned").isEqualTo("1.2.1");
    }

    @Test
    void aHandshakeServersIdentityComesFromItsInitializeResult() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        upstream.serverVersion = "0.9.0";

        assertThat(connector.listToolsWithCacheHints(server(), null).identity())
                .isEqualTo(com.dvarahq.gateway.core.mcp.McpServerIdentity.of("stub", "0.9.0"));
    }

    // --- what the gateway declares on a call ---------------------------------------------------------------------------

    /** Granted to the caller and declared by the server: declared to the server with the caller's settings. */
    @Test
    void anExtensionGrantedAndDeclaredByTheServerIsDeclaredOnTheCall() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.extensions = Map.of(CHARTS, Map.of());
        upstream.extensionData = Map.of(CHARTS, CHARTS_DATA);
        McpRequest request = toolCall(Map.of(CHARTS, Map.of("version", "2")));

        McpResponse response = connector.forward(request);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(upstream.last("tools/call").meta().get("io.modelcontextprotocol/clientCapabilities"))
                .isEqualTo(Map.of("extensions", Map.of(CHARTS, Map.of("version", "2"))));
        assertThat(request.getNegotiatedExtensions()).containsExactly(CHARTS);
        assertThat(request.getUpstreamExtensions()).containsOnlyKeys(CHARTS);
        assertThat(meta(response)).containsEntry(CHARTS, Map.of("chart", "bar"));
    }

    /** Granted to the caller, but the server does not declare it: not declared, not in use. */
    @Test
    void anExtensionTheServerDoesNotDeclareIsNotDeclaredOnTheCall() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.extensionData = Map.of(CHARTS, CHARTS_DATA);
        McpRequest request = toolCall(Map.of(CHARTS, Map.of()));

        McpResponse response = connector.forward(request);

        assertThat(upstream.last("tools/call").meta().get("io.modelcontextprotocol/clientCapabilities"))
                .isEqualTo(Map.of());
        assertThat(request.getNegotiatedExtensions()).isEmpty();
        assertThat(request.getUpstreamExtensions()).isEmpty();
        assertThat(meta(response)).doesNotContainKey(CHARTS);
    }

    /** Declared by the server, but not granted to the caller (it did not ask, or the workspace refused it). */
    @Test
    void anExtensionNotGrantedIsNotDeclaredOnTheCall() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.extensions = Map.of(CHARTS, Map.of());
        McpRequest request = toolCall(null);

        connector.forward(request);

        assertThat(upstream.last("tools/call").meta().get("io.modelcontextprotocol/clientCapabilities"))
                .isEqualTo(Map.of());
        assertThat(request.getNegotiatedExtensions()).isEmpty();
        assertThat(request.getUpstreamExtensions()).containsOnlyKeys(CHARTS);
    }

    /** A handshake server's session is shared by every caller, so nothing is negotiated with it; what it declares is known. */
    @Test
    void nothingIsNegotiatedWithAHandshakeServer() throws Exception {
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        upstream.extensions = Map.of(CHARTS, Map.of());
        upstream.resultMeta = Map.of("io.modelcontextprotocol/related-task", Map.of("taskId", "t-1"));
        McpRequest request = toolCall(Map.of(CHARTS, Map.of()));

        McpResponse response = connector.forward(request);
        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getNegotiatedExtensions()).isEmpty();
        assertThat(request.getUpstreamExtensions()).containsOnlyKeys(CHARTS);
        // The result's _meta comes through the SDK whole, for McpExtensionRelayFilter to decide.
        assertThat(meta(response)).containsKey("io.modelcontextprotocol/related-task");
    }

    /** "Extensions MAY add additional ResultType values": accepted only where the extension is in use. */
    @Test
    void aResultTypeAnExtensionAddsIsAcceptedOnlyWhereItIsInUse() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.extensions = Map.of(CHARTS, Map.of());
        connector.setRelays(new McpExtensionRelays(List.of(
                new McpExtensionRelay(CHARTS, Set.of(CHARTS), Set.of("something_else")))));

        McpRequest negotiated = toolCall("weird", Map.of(CHARTS, Map.of()));
        assertThat(connector.forward(negotiated).getHttpStatus()).isEqualTo(200);

        McpRequest notNegotiated = toolCall("weird", null);
        McpResponse refused = connector.forward(notNegotiated);
        assertThat(refused.getHttpStatus()).isEqualTo(502);
        assertThat(refused.getErrorCode()).isEqualTo("mcp_upstream_error");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> meta(McpResponse response) {
        return response.getBody().get("_meta") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private McpServer server() {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream.url()).endpointPath("/mcp").build();
    }

    private McpRequest toolCall(Map<String, Object> granted) {
        return toolCall("echo", granted);
    }

    private McpRequest toolCall(String tool, Map<String, Object> granted) {
        McpRequest request = McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tools/call")
                .toolName(tool).body(new java.util.LinkedHashMap<>(Map.of("name", tool, "arguments", Map.of())))
                .resolvedServer(server()).grantedExtensions(granted).build();
        return request;
    }
}
