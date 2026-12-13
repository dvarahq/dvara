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
package com.dvarahq.mcp.server.config;

import com.dvarahq.gateway.core.mcp.McpConfigChanges;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;

/**
 * Registers {@link McpConfigRefresher} once the plane has a source of changes and a server cache.
 *
 * <p>A configuration that registers an {@link McpConfigChanges} must be ordered before this one: a bean condition is
 * checked when its configuration is processed, and checked too early it is silently false, and changes never reach
 * the plane without a restart.
 */
@AutoConfiguration(after = McpGatewayAutoConfiguration.class)
@ConditionalOnBean({McpConfigChanges.class, McpServerCache.class})
public class McpConfigRefresherAutoConfiguration {

    @Bean
    McpConfigRefresher mcpConfigRefresher(McpConfigChanges changes,
                                          McpServerCache mcpServerCache,
                                          ApplicationEventPublisher eventPublisher,
                                          MeterRegistry meterRegistry,
                                          org.springframework.beans.factory.ObjectProvider<
                                                  com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector> nativeConnector) {
        McpConfigRefresher refresher = new McpConfigRefresher(changes, mcpServerCache, eventPublisher, meterRegistry);
        refresher.setNativeConnector(nativeConnector.getIfAvailable());
        return refresher;
    }
}
