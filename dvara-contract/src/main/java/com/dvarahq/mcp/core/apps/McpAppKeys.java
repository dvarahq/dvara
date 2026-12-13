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

import java.util.List;
import java.util.Map;

/**
 * The plain names of the MCP Apps extension that the control plane and the gateway share (1.5): the extension id, the
 * {@code _meta} field names, the settings the gateway declares at tool sync, and the audit event a sync writes.
 *
 * <p>the control plane's MCP Apps pages read them; the gateway's {@code McpApps} and {@code McpAppCatalog} use them. Their
 * constants point at these, so the names cannot drift apart.
 */
public final class McpAppKeys {

    /** "This extension is identified as: {@code io.modelcontextprotocol/ui}". */
    public static final String EXTENSION_ID = "io.modelcontextprotocol/ui";
    /** "{@code mimeType} MUST be {@code text/html;profile=mcp-app}". */
    public static final String MIME_TYPE = "text/html;profile=mcp-app";
    public static final String RESOURCE_URI = "resourceUri";
    public static final String VISIBILITY = "visibility";
    /** The settings the gateway declares to a server at tool sync: "{@code mimeTypes}: … (REQUIRED)". */
    public static final Map<String, Object> SYNC_SETTINGS = Map.of("mimeTypes", List.of(MIME_TYPE));
    /** The audit event a sync that pinned templates writes, with each one's hash, size, CSP domains and permissions. */
    public static final String SYNCED_EVENT = "MCP_APP_TEMPLATES_SYNCED";

    private McpAppKeys() {
    }
}
