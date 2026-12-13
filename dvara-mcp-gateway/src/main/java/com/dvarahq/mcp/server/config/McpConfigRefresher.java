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

import com.dvarahq.core.policy.PolicyMutationEvent;
import com.dvarahq.gateway.core.mcp.McpConfigChanges;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Drops what the MCP plane holds when its configuration changes: the server cache and pooled upstream clients on a
 * server change, the compiled policies on a policy change.
 *
 * <p>The changes come from {@link McpConfigChanges}: the config bundle's poller on a gateway serving from the
 * bundle, {@code gateway.yaml} on a gateway that runs alone. Registered by {@code McpConfigRefresherAutoConfiguration}
 * once one exists.
 */
public class McpConfigRefresher {

    private static final Logger log = LoggerFactory.getLogger(McpConfigRefresher.class);

    private final McpServerCache mcpServerCache;
    private final ApplicationEventPublisher eventPublisher;
    private final MeterRegistry meterRegistry;

    public McpConfigRefresher(McpConfigChanges changes,
                               McpServerCache mcpServerCache,
                               ApplicationEventPublisher eventPublisher,
                               MeterRegistry meterRegistry) {
        this.mcpServerCache = mcpServerCache;
        this.eventPublisher = eventPublisher;
        this.meterRegistry = meterRegistry;

        changes.subscribe(this::onConfigChange);
        log.info("MCP config refresher registered — reloading on each config change");
    }

    private void onConfigChange(String tableName) {
        Counter.builder("mcp_config_change_received_total")
                .description("Config change events detected by the version poller (MCP gateway)")
                .tag("table", tableName)
                .register(meterRegistry)
                .increment();

        switch (tableName) {
            case McpConfigChanges.SERVERS -> invalidateMcpCache();
            case McpConfigChanges.POLICIES, "policy_versions" -> reloadPolicies();
            default -> log.debug("Config change on table '{}' — no MCP action needed", tableName);
        }
    }

    /** The native connector whose pooled clients a server change must close, when one exists. */
    private com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector nativeConnector;

    public void setNativeConnector(com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector nativeConnector) {
        this.nativeConnector = nativeConnector;
    }

    private void invalidateMcpCache() {
        try {
            mcpServerCache.invalidateAll();
            log.info("MCP server cache invalidated after an mcp_servers config change");
        } catch (Exception e) {
            log.warn("Failed to invalidate MCP server cache: {}", e.getMessage());
        }
        // Nothing closed pooled native clients on a server change. A client rebuilds itself on
        // next use when its settings changed; this also closes clients (and STDIO subprocesses) of
        // servers that were removed or disabled and will not be used again.
        if (nativeConnector != null) {
            try {
                nativeConnector.evictAll();
            } catch (Exception e) {
                log.warn("Failed to close pooled native MCP clients: {}", e.getMessage());
            }
        }
    }

    private void reloadPolicies() {
        try {
            eventPublisher.publishEvent(new PolicyMutationEvent("*"));
            log.info("MCP policy reload triggered via PolicyMutationEvent");
        } catch (Exception e) {
            log.warn("Failed to trigger MCP policy reload: {}", e.getMessage());
        }
    }
}
