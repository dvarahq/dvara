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
package com.dvarahq.mcp.server.web;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The MCP Registry read API on the gateway, prefix {@code dvara.mcp-gateway.discovery}. Experimental and off
 * by default: with it off, every {@code /mcp/v0.1/...} path is 404.
 *
 * <p>As environment variables: {@code DVARA_MCPGATEWAY_DISCOVERY_ENABLED}, {@code DVARA_MCPGATEWAY_DISCOVERY_NAMESPACE}.
 */
@ConfigurationProperties("dvara.mcp-gateway.discovery")
public class McpRegistryApiProperties {

    /** The reverse-DNS namespace every listed server's name starts with when none is configured. */
    public static final String DEFAULT_NAMESPACE = "local.dvara";

    /** Serve {@code GET /mcp/v0.1/servers} and its per-server reads. Default {@code false}. */
    private boolean enabled = false;

    /**
     * The namespace of every listed server's name: {@code <namespace>/<serverId>}. Reverse DNS of a domain the operator
     * controls, e.g. {@code com.acme.dvara}. Only letters, digits, dots and hyphens; anything else is replaced by a
     * hyphen.
     */
    private String namespace = DEFAULT_NAMESPACE;

    /** Entries per page when the caller sends no {@code limit}. */
    private int defaultLimit = 30;

    /** The largest {@code limit} honoured; a larger one is cut to this. */
    private int maxLimit = 100;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public int getDefaultLimit() {
        return defaultLimit;
    }

    public void setDefaultLimit(int defaultLimit) {
        this.defaultLimit = defaultLimit;
    }

    public int getMaxLimit() {
        return maxLimit;
    }

    public void setMaxLimit(int maxLimit) {
        this.maxLimit = maxLimit;
    }
}
