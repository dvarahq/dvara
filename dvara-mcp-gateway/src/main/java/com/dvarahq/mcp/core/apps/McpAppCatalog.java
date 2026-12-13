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
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tool-sync half of MCP Apps: which tools keep their {@code _meta.ui}, and the pinned hash of each template.
 *
 * <p>The gateway serves the stored catalog, never a server's live list, so what a tool says about its UI reaches a
 * caller only through a sync. A sync keeps it only when the workspace's extension allow-list allows MCP Apps
 * ({@link #offer}) and the server declares it on 2026-07-28, where the gateway declares the extension on the list
 * request so the server describes its tools for it. Then each template a tool points to is read once, and its hash
 * ({@link McpAppTemplate#hash}) is pinned on the tool. The tool's {@code ui} and that hash are part of its pinned
 * definition, so a changed template or a changed {@code ui} is held for approval like a changed description,
 * and the gateway goes on serving only the approved template. Each sync that pinned templates writes
 * {@value #SYNCED_EVENT} with each one's hash, size, CSP domains and permissions, for review.</p>
 */
public class McpAppCatalog {

    private static final Logger log = LoggerFactory.getLogger(McpAppCatalog.class);

    public static final String SYNCED_EVENT = McpAppKeys.SYNCED_EVENT;
    /** The most templates read at one sync; the rest are left unpinned and recorded. */
    static final int MAX_TEMPLATES = 50;

    /** Reads a template from the server being synced; {@code null} when it cannot. */
    @FunctionalInterface
    public interface TemplateReader {
        Map<String, Object> read(String uri) throws Exception;
    }

    private final McpExtensionAllowList fleetDefault;
    private final WorkspaceRepository workspaces;
    private final AuditWriter auditWriter;
    private final Clock clock;

    public McpAppCatalog(McpExtensionAllowList fleetDefault, WorkspaceRepository workspaces, AuditWriter auditWriter,
                         Clock clock) {
        this.fleetDefault = fleetDefault != null ? fleetDefault : McpExtensionAllowList.NONE;
        this.workspaces = workspaces;
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * The extensions to declare to the server at sync: MCP Apps when the server's workspace allows it, else none.
     * The workspace's {@code mcp.extensions.allowed} when set, else the fleet default, as for a caller.
     */
    public Map<String, Object> offer(McpServer server) {
        McpExtensionAllowList list = fleetDefault;
        if (workspaces != null && server.getWorkspaceId() != null) {
            try {
                Map<String, Object> settings = workspaces.findById(server.getWorkspaceId())
                        .map(Workspace::governanceSettings).orElse(null);
                if (settings != null && settings.containsKey(McpExtensionGovernor.WORKSPACE_KEY)) {
                    list = McpExtensionAllowList.parse(settings.get(McpExtensionGovernor.WORKSPACE_KEY));
                }
            } catch (RuntimeException e) {
                log.warn("Could not read the MCP extension allow-list of workspace {}; MCP Apps is not declared to "
                        + "server {}: {}", server.getWorkspaceId(), server.getServerId(), e.toString());
                return Map.of();
            }
        }
        return list.check(McpApps.EXTENSION_ID, McpApps.SYNC_SETTINGS) == null
                ? Map.of(McpApps.EXTENSION_ID, McpApps.SYNC_SETTINGS) : Map.of();
    }

    /**
     * Pins the template of each tool that has one: its hash on {@code uiResourceHash}. A template that cannot be read
     * leaves the tool unpinned, so it is not served until a sync reads it. Changes the tools in place.
     */
    @SuppressWarnings("unchecked")
    public void pinTemplates(McpServer server, List<McpToolDefinition> tools, TemplateReader reader) {
        Map<String, String> hashes = new LinkedHashMap<>();
        List<Map<String, Object>> recorded = new ArrayList<>();
        for (McpToolDefinition tool : tools) {
            String uri = McpApps.resourceUri(tool);
            if (uri == null) {
                continue;
            }
            if (!hashes.containsKey(uri)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("resource_uri", McpAppTemplate.clean(uri));
                String hash = null;
                if (hashes.size() >= MAX_TEMPLATES) {
                    entry.put("error", "too_many_templates");
                } else {
                    try {
                        Map<String, Object> result = reader.read(uri);
                        McpAppTemplate template = null;
                        if (result != null && result.get("contents") instanceof List<?> contents) {
                            for (Object item : contents) {
                                if (item instanceof Map<?, ?> m && uri.equals(m.get("uri"))) {
                                    template = McpAppTemplate.of((Map<String, Object>) m);
                                    break;
                                }
                            }
                        }
                        if (template == null || template.html() == null) {
                            entry.put("error", "not_readable");
                        } else {
                            hash = template.hash();
                            entry.put("hash", hash);
                            entry.put("bytes", template.bytes());
                            entry.put("mime_type", template.mimeType() != null
                                    ? McpAppTemplate.clean(template.mimeType()) : null);
                            entry.put("csp_domains", template.domains().stream().map(McpAppTemplate::clean).toList());
                            entry.put("permissions",
                                    template.permissions().stream().map(McpAppTemplate::clean).toList());
                        }
                    } catch (Exception e) {
                        log.warn("MCP tool sync: server={} could not read MCP App template {}: {}",
                                server.getServerId(), uri, e.toString());
                        entry.put("error", "not_readable");
                    }
                }
                entry.values().removeIf(java.util.Objects::isNull);
                hashes.put(uri, hash);
                recorded.add(entry);
            }
            tool.setUiResourceHash(hashes.get(uri));
        }
        if (!recorded.isEmpty()) {
            audit(server, recorded);
        }
    }

    private void audit(McpServer server, List<Map<String, Object>> templates) {
        log.info("MCP tool sync: server={} MCP App templates {}", server.getServerId(), templates);
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", server.getServerId());
            payload.put("templates", templates);
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), server.getWorkspaceId(), SYNCED_EVENT,
                    payload));
        } catch (RuntimeException e) {
            log.warn("Failed to write {} audit event: {}", SYNCED_EVENT, e.getMessage());
        }
    }
}
