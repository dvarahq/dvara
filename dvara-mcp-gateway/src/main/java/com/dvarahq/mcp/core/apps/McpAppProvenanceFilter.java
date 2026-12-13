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
package com.dvarahq.mcp.core.apps;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records each MCP App template the gateway gives a host: {@value #SERVED_EVENT}, the provenance of what the
 * app showed.
 *
 * <p>MCP Apps asks hosts to "log CSP configurations for security review" and to log "View-initiated RPC calls". The
 * gateway does not render, so it records the exact template it handed over: the hash pinned at sync, the hash of what
 * left the gateway (after the PII and injection filters, which may have changed it), its size, the CSP domains and the
 * permissions it asked for, and the tools that point to it. The app's own tool calls are recorded as every tool call
 * is. It sits at 595, after PII (600) and before the result audit (590), so it sees the body the caller receives.</p>
 */
public class McpAppProvenanceFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpAppProvenanceFilter.class);

    public static final String SERVED_EVENT = "MCP_APP_RESOURCE_SERVED";

    private final AuditWriter auditWriter;
    private final Clock clock;

    public McpAppProvenanceFilter(AuditWriter auditWriter, Clock clock) {
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    @SuppressWarnings("unchecked")
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpResponse response = chain.doFilter(request);
        Object uri = request.getBody() != null ? request.getBody().get("uri") : null;
        if (auditWriter == null || !"resources/read".equals(request.getOperation()) || !McpApps.isTemplate(uri)
                || response == null || response.getBody() == null || response.getHttpStatus() >= 400
                || response.getErrorCode() != null || !(response.getBody().get("contents") instanceof List<?> l)) {
            return response;
        }
        for (Object item : l) {
            if (item instanceof Map<?, ?> m && McpApps.isTemplate(m.get("uri"))) {
                record(request, (String) uri, McpAppTemplate.of((Map<String, Object>) m));
            }
        }
        return response;
    }

    private void record(McpRequest request, String uri, McpAppTemplate served) {
        try {
            List<String> pins = McpAppFilter.pins(request.getResolvedServer(), uri);
            String servedHash = served.hash();
            List<String> tools = new ArrayList<>();
            if (request.getResolvedServer() != null && request.getResolvedServer().getToolCatalog() != null) {
                for (McpToolDefinition tool : request.getResolvedServer().getToolCatalog()) {
                    if (uri.equals(McpApps.resourceUri(tool))) {
                        tools.add(tool.getName());
                    }
                }
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("resource_uri", McpAppTemplate.clean(uri));
            payload.put("tool_names", tools);
            if (!pins.isEmpty()) {
                payload.put("pinned_hash", pins.contains(servedHash) ? servedHash : pins.get(0));
            }
            payload.put("served_hash", servedHash);
            // A PII redaction or an injection sanitize changed the HTML on its way out.
            payload.put("modified", !pins.contains(servedHash));
            payload.put("bytes", served.bytes());
            payload.put("csp_domains", served.domains().stream().map(McpAppTemplate::clean).toList());
            payload.put("permissions", served.permissions().stream().map(McpAppTemplate::clean).toList());
            if (request.getMcpClientName() != null) {
                payload.put("client_name", McpAppTemplate.clean(request.getMcpClientName()));
            }
            if (request.getTraceId() != null) {
                payload.put("trace_id", request.getTraceId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), request.getWorkspaceId(), SERVED_EVENT,
                    payload));
        } catch (RuntimeException e) {
            // The template was checked and served; a failed record does not take it back.
            log.warn("Failed to write {} audit event: {}", SERVED_EVENT, e.getMessage());
        }
    }

    @Override
    public int order() {
        // After PII (600), before the result audit (590): the body the caller receives.
        return 595;
    }
}
