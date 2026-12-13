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
package com.dvarahq.mcp.core.registry;

import com.dvarahq.gateway.core.mcp.LocalMcpServerCache;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.mcp.core.McpGatewayProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The open side of the MCP server cache seam: with no cache installed, the plane holds the servers it looks up
 * in this gateway's memory, reads the repository once per server and lifetime, and needs no cluster member. An add-on
 * that shares a cache across gateways is tested with it.
 */
class McpServerCacheOpenDefaultTest {

    @Test
    void theOpenDefaultHoldsLookupsInThisGatewaysMemory() {
        McpServerRepository repository = mock(McpServerRepository.class);
        McpServer server = McpServer.builder().serverId("files").workspaceId("ws-1").url("http://files").build();
        when(repository.findByServerIdAndWorkspaceId("files", "ws-1")).thenReturn(Optional.of(server));

        McpServerCache cache = new McpGatewayAutoConfiguration().mcpServerCache(repository, new McpGatewayProperties());

        assertThat(cache).isInstanceOf(LocalMcpServerCache.class);
        assertThat(cache.get("files", "ws-1")).map(McpServer::getUrl).contains("http://files");
        assertThat(cache.get("files", "ws-1")).isPresent();
        verify(repository, times(1)).findByServerIdAndWorkspaceId("files", "ws-1");

        cache.invalidateAll();
        cache.get("files", "ws-1");
        verify(repository, times(2)).findByServerIdAndWorkspaceId("files", "ws-1");
    }

    @Test
    void theOpenDefaultBacksOffForAnInstalledCache() throws NoSuchMethodException {
        var method = McpGatewayAutoConfiguration.class.getMethod("mcpServerCache",
                McpServerRepository.class, McpGatewayProperties.class);
        ConditionalOnMissingBean missing = method.getAnnotation(ConditionalOnMissingBean.class);

        assertThat(missing).isNotNull();
        assertThat(missing.value()).containsExactly(McpServerCache.class);
    }
}
