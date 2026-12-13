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

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.extension.McpExtensionRelay;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The MCP Apps extension: SEP-1865, {@code modelcontextprotocol/ext-apps},
 * {@code specification/2026-01-26/apps.mdx}.
 *
 * <p>"This extension is identified as: {@code io.modelcontextprotocol/ui}." A server offers a UI as a {@code ui://}
 * resource of type {@code text/html;profile=mcp-app}, and a tool points to it in {@code _meta.ui.resourceUri}. The host
 * renders it in a sandboxed iframe, and the app's own {@code tools/call} and {@code resources/read} reach the server
 * through the host, so through the gateway as ordinary requests. The gateway is not the host: it never renders a UI.
 * It decides which tools carry {@code _meta.ui}, and which templates reach the host, under the rule that an
 * extension is in use only when the caller, the workspace and the upstream all agree.</p>
 */
public final class McpApps {

    /** "This extension is identified as: {@code io.modelcontextprotocol/ui}" ({@link McpAppKeys}, the contract). */
    public static final String EXTENSION_ID = McpAppKeys.EXTENSION_ID;
    /** "{@code mimeType} MUST be {@code text/html;profile=mcp-app}". */
    public static final String MIME_TYPE = McpAppKeys.MIME_TYPE;
    /** The {@code _meta} key on a tool and on a template. */
    public static final String META_KEY = "ui";
    /** "The flat {@code _meta["ui/resourceUri"]} format is deprecated." Still read, never passed on. */
    public static final String DEPRECATED_META_KEY = "ui/resourceUri";
    /** "URI MUST start with {@code ui://} scheme". */
    public static final String SCHEME = "ui://";
    public static final String RESOURCE_URI = McpAppKeys.RESOURCE_URI;
    public static final String VISIBILITY = McpAppKeys.VISIBILITY;
    public static final String MODEL = "model";
    public static final String APP = "app";

    /**
     * The relay: the two {@code _meta} keys the extension defines, removed from a result where it is not in
     * use. It adds no result type.
     */
    public static final McpExtensionRelay RELAY = new McpExtensionRelay(EXTENSION_ID,
            Set.of(META_KEY, DEPRECATED_META_KEY), Set.of());

    /** The settings the gateway declares to a server at tool sync: "{@code mimeTypes}: … (REQUIRED)". */
    public static final Map<String, Object> SYNC_SETTINGS = McpAppKeys.SYNC_SETTINGS;

    /** Where a template URI names its server on {@code /mcp}: {@code ui://dvara-mcp/<serverId>/<the rest>}. */
    static final String GATEWAY_AUTHORITY = "dvara-mcp";
    private static final String GATEWAY_PREFIX = SCHEME + GATEWAY_AUTHORITY + "/";

    private McpApps() {
    }

    /**
     * A tool's {@code _meta.ui} as the catalog keeps it: {@code resourceUri} when it is a {@code ui://} URI, and
     * {@code visibility} with only {@code model} and {@code app}. The deprecated flat key is read when {@code ui} has no
     * URI. Every other key is dropped. {@code null} when nothing is left.
     */
    public static Map<String, Object> toolUi(Map<String, Object> meta) {
        if (meta == null) {
            return null;
        }
        Map<String, Object> ui = new LinkedHashMap<>();
        Object declared = meta.get(META_KEY);
        Map<?, ?> m = declared instanceof Map<?, ?> d ? d : Map.of();
        Object uri = m.get(RESOURCE_URI) != null ? m.get(RESOURCE_URI) : meta.get(DEPRECATED_META_KEY);
        if (uri instanceof String s && s.startsWith(SCHEME) && s.length() > SCHEME.length()) {
            ui.put(RESOURCE_URI, s);
        }
        if (m.get(VISIBILITY) instanceof List<?> list) {
            List<String> visibility = new ArrayList<>();
            for (Object v : list) {
                if ((MODEL.equals(v) || APP.equals(v)) && !visibility.contains(v)) {
                    visibility.add((String) v);
                }
            }
            ui.put(VISIBILITY, visibility);
        }
        return ui.isEmpty() ? null : ui;
    }

    /** "{@code visibility} defaults to {@code ["model", "app"]} if omitted". */
    public static boolean modelVisible(Map<String, Object> ui) {
        return ui == null || !(ui.get(VISIBILITY) instanceof List<?> list) || list.contains(MODEL);
    }

    /** The template a tool points to, or {@code null}. */
    public static String resourceUri(McpToolDefinition tool) {
        return tool != null && tool.getUi() != null && tool.getUi().get(RESOURCE_URI) instanceof String s ? s : null;
    }

    /** Whether the server declared MCP Apps at its last sync. */
    public static boolean declaredBy(McpServer server) {
        return server != null && server.getDeclaredExtensions() != null
                && server.getDeclaredExtensions().containsKey(EXTENSION_ID);
    }

    /** Whether the caller was granted MCP Apps on this request (its declaration, the allow-list and policy). */
    public static boolean granted(McpRequest request) {
        return request.getGrantedExtensions() != null && request.getGrantedExtensions().containsKey(EXTENSION_ID);
    }

    /** Whether MCP Apps was negotiated with the upstream on this call. */
    public static boolean negotiated(McpRequest request) {
        return request.getNegotiatedExtensions() != null && request.getNegotiatedExtensions().contains(EXTENSION_ID);
    }

    /** Whether a URI is a template URI. */
    public static boolean isTemplate(Object uri) {
        return uri instanceof String s && s.startsWith(SCHEME);
    }

    /**
     * A server's template URI as {@code /mcp} gives it. One endpoint serves every server of a workspace, so the URI
     * names its server, and it keeps the {@code ui://} scheme a host checks for.
     */
    public static String wrap(String serverId, String uri) {
        return GATEWAY_PREFIX + serverId + "/" + uri.substring(SCHEME.length());
    }

    /** The server and its own URI for a URI {@link #wrap} gave, or {@code null}. */
    public static String[] unwrap(String given) {
        if (given == null || !given.startsWith(GATEWAY_PREFIX)) {
            return null;
        }
        int slash = given.indexOf('/', GATEWAY_PREFIX.length());
        if (slash <= GATEWAY_PREFIX.length() || slash == given.length() - 1) {
            return null;
        }
        return new String[]{given.substring(GATEWAY_PREFIX.length(), slash), SCHEME + given.substring(slash + 1)};
    }
}
