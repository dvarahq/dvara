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
package com.dvarahq.mcp.core.file;

import static org.assertj.core.api.Assertions.assertThat;

import com.dvarahq.gateway.core.mcp.McpConfigChanges;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The open default of the plane's changes reloads from gateway.yaml. */
class GatewayYamlMcpReloaderTest {

    @TempDir
    Path dir;

    private record Plane(GatewayYamlMcpReloader reloader, FileMcpServerRepository servers,
                         FileVirtualMcpServerRepository virtuals, FileMcpSignInSettingsRepository signIn,
                         List<String> heard) {
    }

    private Plane start(String yaml) throws Exception {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, yaml);
        Map<String, String> env = Map.of("DVARA_CONFIG_FILE", file.toString());
        GatewayYamlMcp mcp = GatewayYamlMcp.load(env::get);
        FileMcpServerRepository servers = new FileMcpServerRepository(mcp.servers());
        FileVirtualMcpServerRepository virtuals = new FileVirtualMcpServerRepository(mcp.virtualServers());
        FileMcpSignInSettingsRepository signIn = new FileMcpSignInSettingsRepository(mcp.signIn());
        GatewayYamlMcpReloader reloader = new GatewayYamlMcpReloader(env::get, servers, virtuals, signIn);
        List<String> heard = new ArrayList<>();
        reloader.subscribe(heard::add);
        return new Plane(reloader, servers, virtuals, signIn, heard);
    }

    private void write(String yaml) throws Exception {
        Files.writeString(dir.resolve("gateway.yaml"), yaml);
    }

    @Test
    void anUnchangedFileChangesNothing() throws Exception {
        Plane plane = start("mcp:\n  servers:\n    - server_id: a\n      url: https://a\n");
        assertThat(plane.reloader().checkNow()).isFalse();
        assertThat(plane.heard()).isEmpty();
    }

    @Test
    void aChangeIsTaken_andTheSubscribersHearIt() throws Exception {
        Plane plane = start("mcp:\n  servers:\n    - server_id: a\n      url: https://a\n");
        plane.servers().save(plane.servers().findAll().get(0).toBuilder()
                .toolCatalog(List.of(McpToolDefinition.builder().name("t").build())).build());

        write("""
                mcp:
                  servers:
                    - server_id: a
                      url: https://a
                    - server_id: b
                      url: https://b
                  virtual_servers:
                    - name: v
                      members: [a, b]
                  sign_in:
                    consent_page_url: https://login.example.com/consent
                """);

        assertThat(plane.reloader().checkNow()).isTrue();
        assertThat(plane.servers().findAll()).extracting(McpServer::getServerId).containsExactly("a", "b");
        assertThat(plane.servers().findByServerIdAndWorkspaceId("a", "default")).get()
                .satisfies(s -> assertThat(s.getToolCatalog()).hasSize(1));   // learned catalogue kept
        assertThat(plane.virtuals().findByNameAndWorkspaceId("v", "default")).isPresent();
        assertThat(plane.signIn().current().settings().consentPageUrl())
                .isEqualTo("https://login.example.com/consent");
        assertThat(plane.signIn().current().version()).isEqualTo(2);
        assertThat(plane.heard()).containsExactly(McpConfigChanges.SERVERS);
    }

    @Test
    void aServerRemovedFromTheFileIsGone() throws Exception {
        Plane plane = start("mcp:\n  servers:\n    - server_id: a\n      url: https://a\n");
        write("mcp:\n  servers: []\n");
        assertThat(plane.reloader().checkNow()).isTrue();
        assertThat(plane.servers().findAll()).isEmpty();
    }

    @Test
    void anInvalidChangeIsRefused_andThePlaneKeepsWhatItHas() throws Exception {
        Plane plane = start("mcp:\n  servers:\n    - server_id: a\n      url: https://a\n");
        write("mcp:\n  servers:\n    - url: https://nameless\n");

        assertThat(plane.reloader().checkNow()).isFalse();
        assertThat(plane.reloader().checkNow()).isFalse();   // logged once, not again until the file changes
        assertThat(plane.servers().findAll()).extracting(McpServer::getServerId).containsExactly("a");
        assertThat(plane.heard()).isEmpty();
    }

    @Test
    void aMissingFileChangesNothing() throws Exception {
        Plane plane = start("mcp:\n  servers:\n    - server_id: a\n      url: https://a\n");
        Files.delete(dir.resolve("gateway.yaml"));
        assertThat(plane.reloader().checkNow()).isFalse();
        assertThat(plane.servers().findAll()).hasSize(1);
    }
}
