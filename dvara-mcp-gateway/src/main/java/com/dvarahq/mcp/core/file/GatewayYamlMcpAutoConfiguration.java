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

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.mcp.VirtualMcpServerRepository;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository;
import com.dvarahq.mcp.core.ConditionalOnMcpDataPlane;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * The MCP plane of a gateway that runs alone: servers, virtual servers and sign-in settings from
 * {@code gateway.yaml}'s {@code mcp} section, consents in memory, and tool-call records in the audit record.
 *
 * <p><b>Only where the gateway reads {@code gateway.yaml}</b>: not serving from the config bundle. A gateway that
 * serves from the bundle reads these from it, and none of this starts there.
 *
 * <p><b>Another source wins.</b> Each bean steps aside when the context already has one of its type. A store kept
 * on the gateway's own disk registers its tool-call store as the primary one, so it wins whichever starts first.
 */
@AutoConfiguration(beforeName = "com.dvarahq.mcp.core.McpToolSyncAutoConfiguration")
@ConditionalOnMcpDataPlane
@ConditionalOnProperty(name = "dvara.data-plane.serve-from-bundle", havingValue = "false", matchIfMissing = true)
public class GatewayYamlMcpAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(GatewayYamlMcpAutoConfiguration.class);

    @Bean
    GatewayYamlMcp gatewayYamlMcp(Environment environment) {
        GatewayYamlMcp mcp = GatewayYamlMcp.load(environment::getProperty);
        log.info("The MCP plane reads gateway.yaml: {} server(s), {} virtual server(s), {} sign-in provider(s).",
                mcp.servers().size(), mcp.virtualServers().size(), mcp.signIn().providers().size());
        return mcp;
    }

    @Bean
    @ConditionalOnMissingBean(McpServerRepository.class)
    public FileMcpServerRepository fileMcpServerRepository(GatewayYamlMcp mcp) {
        return new FileMcpServerRepository(mcp.servers());
    }

    @Bean
    @ConditionalOnMissingBean(VirtualMcpServerRepository.class)
    public FileVirtualMcpServerRepository fileVirtualMcpServerRepository(GatewayYamlMcp mcp) {
        return new FileVirtualMcpServerRepository(mcp.virtualServers());
    }

    @Bean
    @ConditionalOnMissingBean(McpSignInSettingsRepository.class)
    public FileMcpSignInSettingsRepository fileMcpSignInSettingsRepository(GatewayYamlMcp mcp) {
        return new FileMcpSignInSettingsRepository(mcp.signIn());
    }

    /**
     * Reloads the three from the file when it changes, every {@code dvara.mcp-gateway.config-file-check-seconds}
     * (default 5; 0 turns the check off). A store another source supplies is left alone.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(com.dvarahq.gateway.core.mcp.McpConfigChanges.class)
    public GatewayYamlMcpReloader gatewayYamlMcpReloader(Environment environment,
            org.springframework.beans.factory.ObjectProvider<FileMcpServerRepository> servers,
            org.springframework.beans.factory.ObjectProvider<FileVirtualMcpServerRepository> virtualServers,
            org.springframework.beans.factory.ObjectProvider<FileMcpSignInSettingsRepository> signIn) {
        GatewayYamlMcpReloader reloader = new GatewayYamlMcpReloader(environment::getProperty,
                servers.getIfAvailable(), virtualServers.getIfAvailable(), signIn.getIfAvailable());
        int seconds = environment.getProperty("dvara.mcp-gateway.config-file-check-seconds", Integer.class, 5);
        if (seconds > 0) {
            reloader.start(java.time.Duration.ofSeconds(seconds));
        }
        return reloader;
    }

    @Bean
    @ConditionalOnMissingBean(McpConsentGrantRepository.class)
    public InMemoryMcpConsentGrantRepository inMemoryMcpConsentGrantRepository() {
        return new InMemoryMcpConsentGrantRepository();
    }

    /** The plane writes its audit records through the same writer, so it is always there. */
    @Bean
    @ConditionalOnMissingBean(McpToolCallRepository.class)
    public AuditChainMcpToolCallRepository auditChainMcpToolCallRepository(AuditWriter auditWriter) {
        return new AuditChainMcpToolCallRepository(auditWriter);
    }
}
