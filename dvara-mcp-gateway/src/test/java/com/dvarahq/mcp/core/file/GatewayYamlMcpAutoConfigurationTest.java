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

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.mcp.VirtualMcpServerRepository;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Where the gateway.yaml MCP stores start, and where they step aside. */
@Tag("integration")
class GatewayYamlMcpAutoConfigurationTest {

    @TempDir
    Path dir;

    private ApplicationContextRunner runner() throws Exception {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, """
                mcp:
                  servers:
                    - server_id: github
                      url: https://api.example.com/mcp
                """);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GatewayYamlMcpAutoConfiguration.class))
                .withBean(AuditWriter.class, () -> event -> { })
                .withPropertyValues("DVARA_CONFIG_FILE=" + file, "dvara.mcp-gateway.config-file-check-seconds=0");
    }

    @Test
    void aGatewayThatRunsAloneReadsItsMcpServersFromTheFile() throws Exception {
        runner().run(context -> {
            assertThat(context.getBean(McpServerRepository.class).findByServerIdAndWorkspaceId("github", "default"))
                    .isPresent();
            assertThat(context).hasSingleBean(VirtualMcpServerRepository.class)
                    .hasSingleBean(McpSignInSettingsRepository.class)
                    .hasSingleBean(McpConsentGrantRepository.class);
            assertThat(context.getBean(McpToolCallRepository.class))
                    .isInstanceOf(AuditChainMcpToolCallRepository.class);
        });
    }

    @Test
    void theFileIsTheSourceOfThePlanesChanges() throws Exception {
        runner().run(context -> assertThat(context.getBean(com.dvarahq.gateway.core.mcp.McpConfigChanges.class))
                .isInstanceOf(GatewayYamlMcpReloader.class));
    }

    @Test
    void aGatewayServingFromTheBundleStartsNoneOfIt() throws Exception {
        runner().withPropertyValues("dvara.data-plane.serve-from-bundle=true").run(context ->
                assertThat(context).doesNotHaveBean(GatewayYamlMcp.class)
                        .doesNotHaveBean(McpServerRepository.class)
                        .doesNotHaveBean(McpToolCallRepository.class)
                        .doesNotHaveBean(com.dvarahq.gateway.core.mcp.McpConfigChanges.class));
    }

    @Test
    void anotherSourceWins() throws Exception {
        McpServerRepository other = Mockito.mock(McpServerRepository.class);
        runner().withBean("otherServers", McpServerRepository.class, () -> other).run(context -> {
            assertThat(context.getBean(McpServerRepository.class)).isSameAs(other);
            assertThat(context).hasSingleBean(VirtualMcpServerRepository.class);
        });
    }

    @Test
    void aMistakeInTheSectionStopsTheStart() throws Exception {
        ApplicationContextRunner runner = runner();
        Files.writeString(dir.resolve("gateway.yaml"), "mcp:\n  servers:\n    - url: https://x\n");
        runner.run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("mcp.servers[0].server_id: required field is missing");
                });
    }
}
