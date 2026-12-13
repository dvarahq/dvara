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

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A pooled native client is rebuilt when anything it was built from changes. Before, the pool
 * was keyed by server id alone and nothing evicted on a config change, so a rotated credential or a
 * changed URL kept using the first client forever.
 */
class NativeMcpUpstreamConnectorFingerprintTest {

    private static McpServer server() {
        return McpServer.builder().id("s1").serverId("github").transport(McpTransport.STREAMABLE_HTTP)
                .url("https://mcp.example.com").endpointPath("/mcp").build();
    }

    @Test
    void theSameSettingsAndCredentialGiveTheSameFingerprint() {
        assertThat(NativeMcpUpstreamConnector.fingerprint(server(), "token-1"))
                .isEqualTo(NativeMcpUpstreamConnector.fingerprint(server(), "token-1"));
    }

    @Test
    void anyChangeToWhatTheClientIsBuiltFromChangesTheFingerprint() {
        String base = NativeMcpUpstreamConnector.fingerprint(server(), "token-1");

        McpServer url = server();
        url.setUrl("https://other.example.com");
        McpServer path = server();
        path.setEndpointPath("/v2/mcp");
        McpServer transport = server();
        transport.setTransport(McpTransport.SSE);
        McpServer stdio = server();
        stdio.setCommand("npx");
        stdio.setArgs(List.of("server"));

        assertThat(List.of(
                NativeMcpUpstreamConnector.fingerprint(server(), "token-2"),
                NativeMcpUpstreamConnector.fingerprint(url, "token-1"),
                NativeMcpUpstreamConnector.fingerprint(path, "token-1"),
                NativeMcpUpstreamConnector.fingerprint(transport, "token-1"),
                NativeMcpUpstreamConnector.fingerprint(stdio, "token-1")))
                .doesNotContain(base)
                .doesNotHaveDuplicates();
    }

    @Test
    void environmentOrderDoesNotChangeTheFingerprint_andTheCredentialIsNotInIt() {
        Map<String, String> ab = new LinkedHashMap<>();
        ab.put("A", "1");
        ab.put("B", "2");
        Map<String, String> ba = new LinkedHashMap<>();
        ba.put("B", "2");
        ba.put("A", "1");
        McpServer first = server();
        first.setEnv(ab);
        McpServer second = server();
        second.setEnv(ba);

        String fingerprint = NativeMcpUpstreamConnector.fingerprint(first, "super-secret-token");
        assertThat(fingerprint).isEqualTo(NativeMcpUpstreamConnector.fingerprint(second, "super-secret-token"));
        assertThat(fingerprint).doesNotContain("super-secret-token").hasSize(64);
    }

    /** A bundle from a 1.8.1 the control plane carries no row id; the pool keys on the server instead. */
    @Test
    void aServerWithNoRowIdIsPooledByWorkspaceAndServerId() {
        McpServer noId = McpServer.builder().serverId("github").workspaceId("acme").build();
        assertThat(NativeMcpUpstreamConnector.poolKey(noId)).isEqualTo("acme/github");
        assertThat(NativeMcpUpstreamConnector.poolKey(server())).isEqualTo("s1");
        new NativeMcpUpstreamConnector().evict(null);
    }
}
