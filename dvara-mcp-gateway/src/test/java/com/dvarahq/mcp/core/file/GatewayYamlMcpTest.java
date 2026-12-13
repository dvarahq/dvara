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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dvarahq.gateway.core.mcp.McpAuthMode;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.mcp.VirtualMcpServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@code mcp} section of gateway.yaml, read and checked. */
class GatewayYamlMcpTest {

    private static final String FULL = """
            workspaces:
              - id: acme
            mcp:
              servers:
                - server_id: github
                  workspace: acme
                  transport: streamable_http
                  url: https://api.example.com/mcp
                  credential_ref: GITHUB_TOKEN
                  auth_mode: delegated
                  tags: [code]
                  allowed_users: {groups: [analysts], agents: [planner]}
                  tools:
                    - name: search_code
                      description: Search the code
                      input_schema: {type: object}
                - server_id: files
                  transport: STDIO
                  command: npx
                  args: [-y, server-files]
                  env: {ROOT: /data}
              virtual_servers:
                - name: everyday
                  workspace: acme
                  members: [github]
                  tools: [search_code]
              sign_in:
                consent_page_url: https://login.example.com/consent/
            """;

    @Test
    void readsServersVirtualServersAndSignIn() {
        GatewayYamlMcp mcp = GatewayYamlMcp.parse(FULL, "gateway.yaml");

        assertThat(mcp.servers()).hasSize(2);
        McpServer github = mcp.servers().get(0);
        assertThat(github.getId()).isEqualTo("acme:github");
        assertThat(github.getWorkspaceId()).isEqualTo("acme");
        assertThat(github.getTransport()).isEqualTo(McpTransport.STREAMABLE_HTTP);
        assertThat(github.getUrl()).isEqualTo("https://api.example.com/mcp");
        assertThat(github.getCredentialRef()).isEqualTo("GITHUB_TOKEN");
        assertThat(github.getAuthMode()).isEqualTo(McpAuthMode.DELEGATED);
        assertThat(github.getTags()).containsExactly("code");
        assertThat(github.getAllowedUsers().groups()).containsExactly("analysts");
        assertThat(github.getAllowedUsers().agents()).containsExactly("planner");
        assertThat(github.getToolCatalog()).singleElement().satisfies(t -> {
            assertThat(t.getName()).isEqualTo("search_code");
            assertThat(t.getInputSchema()).containsEntry("type", "object");
        });
        assertThat(github.getStatus()).isEqualTo(McpServerStatus.ACTIVE);

        McpServer files = mcp.servers().get(1);
        assertThat(files.getWorkspaceId()).isEqualTo("default");
        assertThat(files.getTransport()).isEqualTo(McpTransport.STDIO);
        assertThat(files.getArgs()).containsExactly("-y", "server-files");
        assertThat(files.getEnv()).containsEntry("ROOT", "/data");
        assertThat(files.getAuthMode()).isEqualTo(McpAuthMode.STORED);

        VirtualMcpServer everyday = mcp.virtualServers().get(0);
        assertThat(everyday.getMemberServerIds()).containsExactly("github");
        assertThat(everyday.getToolAllowList()).containsExactly("search_code");

        assertThat(mcp.signIn().consentPageUrl()).isEqualTo("https://login.example.com/consent");
    }

    @Test
    void noSectionMeansNone() {
        assertThat(GatewayYamlMcp.parse("workspaces: []\n", "gateway.yaml")).isEqualTo(GatewayYamlMcp.NONE);
    }

    @Test
    void everyMistakeIsNamed_andStopsTheStart() {
        String bad = """
                mcp:
                  servers:
                    - transport: STREAMABLE_HTTP
                    - server_id: a
                      transport: carrier_pigeon
                      url: https://a
                    - server_id: b
                    - server_id: c
                      url: https://c
                    - server_id: c
                      url: https://c
                  virtual_servers:
                    - name: v
                      members: [missing]
                  surprise: true
                """;
        assertThatThrownBy(() -> GatewayYamlMcp.parse(bad, "gateway.yaml"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mcp.servers[0].server_id: required field is missing")
                .hasMessageContaining("mcp.servers[1].transport: unsupported value 'carrier_pigeon'")
                .hasMessageContaining("mcp.servers[2]: url is required")
                .hasMessageContaining("mcp.servers[4]: server c is declared twice in workspace default")
                .hasMessageContaining("mcp.virtual_servers[0].members: missing is not a server of workspace default")
                .hasMessageContaining("mcp.surprise: not a setting");
    }

    @Test
    void readsTheFileTheGatewayReads_withEnvironmentValues(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("custom.yaml");
        Files.writeString(file, """
                mcp:
                  servers:
                    - server_id: s
                      url: ${MCP_URL}
                      credential_ref: ${MCP_CRED:-fallback}
                """);
        Map<String, String> env = Map.of("DVARA_CONFIG_FILE", file.toString(), "MCP_URL", "https://x/mcp");

        GatewayYamlMcp mcp = GatewayYamlMcp.load(env::get);

        assertThat(mcp.servers().get(0).getUrl()).isEqualTo("https://x/mcp");
        assertThat(mcp.servers().get(0).getCredentialRef()).isEqualTo("fallback");
    }

    @Test
    void noFileMeansNone(@TempDir Path dir) {
        Map<String, String> env = Map.of("DVARA_CONFIG_FILE", dir.resolve("absent.yaml").toString());
        assertThat(GatewayYamlMcp.load(env::get)).isEqualTo(GatewayYamlMcp.NONE);
    }
}
