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
package com.dvarahq.mcp.core.health;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerHealthChecker;
import com.dvarahq.gateway.core.mcp.McpServerHealthResult;
import com.dvarahq.mcp.core.upstream.UpstreamFailureReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

public class DefaultMcpServerHealthChecker implements McpServerHealthChecker {

    private static final Logger log = LoggerFactory.getLogger(DefaultMcpServerHealthChecker.class);

    private final RestClient restClient;

    public DefaultMcpServerHealthChecker(RestClient restClient) {
        this.restClient = restClient;
    }

    @Override
    public McpServerHealthResult checkHealth(McpServer server) {
        long startTime = System.currentTimeMillis();
        try {
            restClient.get()
                    .uri(server.getUrl())
                    .retrieve()
                    .toBodilessEntity();

            long latencyMs = System.currentTimeMillis() - startTime;
            return McpServerHealthResult.healthy(200, latencyMs);

        } catch (org.springframework.web.client.HttpClientErrorException e) {
            // The server answered. An MCP endpoint commonly refuses a plain GET (405) or asks for a
            // credential (401), which says it is up; only a server error or no answer says it is down.
            long latencyMs = System.currentTimeMillis() - startTime;
            return McpServerHealthResult.healthy(e.getStatusCode().value(), latencyMs);

        } catch (org.springframework.web.client.HttpServerErrorException e) {
            long latencyMs = System.currentTimeMillis() - startTime;
            log.warn("MCP health check failed: server={} status={}", server.getServerId(), e.getStatusCode().value());
            return McpServerHealthResult.unhealthy(
                    "HTTP " + e.getStatusCode().value() + ": " + e.getStatusText());

        } catch (Exception e) {
            log.warn("MCP health check error: server={} error={}", server.getServerId(), e.getMessage());
            // Shown in the control plane, to a workspace user in the workspace pages: our sentence, never the
            // library's text, which can name an internal address.
            return McpServerHealthResult.unhealthy(UpstreamFailureReason.describe(e));
        }
    }
}
