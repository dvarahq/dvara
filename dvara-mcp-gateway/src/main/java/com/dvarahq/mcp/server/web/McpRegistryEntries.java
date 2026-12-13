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

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.registry.RegistryListing;
import com.dvarahq.gateway.core.registry.RegistryStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A registered MCP server as an MCP Registry {@code ServerResponse}: a {@code server.json} (schema
 * {@value #SCHEMA}) and the registry's own {@code _meta}. See {@code docs/adr/REGISTRY-ENTRY-SHAPE.md}.
 *
 * <p><b>Only what a caller may see.</b> The one remote is the gateway's own MCP endpoint, never the upstream's URL,
 * command, OpenAPI spec, credential reference or headers. The owner and anything held for approval stay in the control plane.
 *
 * <p><b>The remote is the server's own address.</b> Each entry's one remote is
 * {@code <gateway>/mcp/<serverId>}, where the server's tools appear under their own names and nothing else of the
 * workspace is seen; every call is governed as on {@code /mcp} ({@link McpServerAddress}). A server whose id cannot
 * be one path segment (it holds a slash) keeps the workspace's {@code /mcp}. {@code _meta["com.dvarahq/gateway"]}
 * still names the workspace's endpoint ({@code workspaceUrl}) and the prefix its tools carry there
 * ({@code toolPrefix}), for a host that uses every server at once.
 */
final class McpRegistryEntries {

    /** The {@code server.json} schema the entries follow. */
    static final String SCHEMA = "https://static.modelcontextprotocol.io/schemas/2025-12-11/server.schema.json";

    /** The registry-managed metadata block of the generic registry API: status and whether this is the latest. */
    static final String REGISTRY_META = "io.modelcontextprotocol.registry/official";

    /** DVARA's own metadata block, reverse-DNS namespaced as the API requires. */
    static final String DVARA_META = "com.dvarahq/gateway";

    /** The version given to a server that reported none, or one the schema would refuse. */
    static final String UNKNOWN_VERSION = "0.0.0";

    /** {@code server.json} limits. */
    static final int MAX_DESCRIPTION = 100;
    static final int MAX_TITLE = 100;
    static final int MAX_NAME = 200;
    static final int MAX_TOOLS = 200;

    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.+_-]{0,254}");
    /** A version the registry reads as a range ({@code 1.x}) and refuses. */
    private static final Pattern RANGE = Pattern.compile("(^|\\.)[xX](\\.|$)");

    private McpRegistryEntries() {
    }

    /** {@code namespace} with every character the name pattern does not allow replaced by a hyphen. */
    static String namespace(String configured) {
        String n = configured == null || configured.isBlank() ? McpRegistryApiProperties.DEFAULT_NAMESPACE
                : configured.strip().replaceAll("[^a-zA-Z0-9.-]", "-");
        return n.isEmpty() ? McpRegistryApiProperties.DEFAULT_NAMESPACE : n;
    }

    /** The server-name half of a registry name: the server id, with characters the pattern refuses as hyphens. */
    static String serverPart(String serverId) {
        return serverId.replaceAll("[^a-zA-Z0-9._-]", "-");
    }

    /** {@code <namespace>/<serverId>}, cut to the schema's 200 characters. */
    static String name(String namespace, String serverId) {
        String name = namespace + "/" + serverPart(serverId);
        return name.length() <= MAX_NAME ? name : name.substring(0, MAX_NAME);
    }

    /** The version a server reported, when the schema accepts it; else {@value #UNKNOWN_VERSION}. */
    static String version(McpServer server) {
        RegistryListing listing = server.getListing();
        String v = listing == null ? null : listing.getVersion();
        if (v == null || !VERSION.matcher(v).matches() || RANGE.matcher(v).find()) {
            return UNKNOWN_VERSION;
        }
        return v;
    }

    /**
     * The {@code ServerResponse} for one ACTIVE server.
     *
     * @param namespace  the configured namespace, already cleaned by {@link #namespace}
     * @param mcpUrl     the gateway's MCP endpoint, absolute ({@code https://gw.example.com/mcp})
     */
    static Map<String, Object> response(McpServer server, String namespace, String mcpUrl) {
        String serverUrl = serverUrl(mcpUrl, server.getServerId());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("$schema", SCHEMA);
        detail.put("name", name(namespace, server.getServerId()));
        RegistryListing listing = server.getListing();
        if (listing != null && listing.getName() != null) {
            detail.put("title", cut(listing.getName(), MAX_TITLE));
        }
        detail.put("description", cut("MCP server " + server.getServerId() + ", governed by the DVARA gateway",
                MAX_DESCRIPTION));
        detail.put("version", version(server));
        detail.put("remotes", List.of(remote(serverUrl)));

        Map<String, Object> registry = new LinkedHashMap<>();
        registry.put("status", RegistryStatus.of(server.getStatus()).wireName());
        registry.put("isLatest", true);

        Map<String, Object> dvara = new LinkedHashMap<>();
        dvara.put("serverId", server.getServerId());
        dvara.put("workspaceUrl", mcpUrl);
        dvara.put("toolPrefix", server.getServerId() + "__");
        List<String> tools = toolNames(server.getToolCatalog());
        if (!tools.isEmpty()) {
            dvara.put("tools", tools);
        }
        if (server.getTags() != null && !server.getTags().isEmpty()) {
            dvara.put("tags", List.copyOf(server.getTags()));
        }
        dvara.put("state", server.getStatus() != null ? server.getStatus().name() : McpServerStatus.ACTIVE.name());
        if (listing != null && listing.getName() != null) {
            dvara.put("serverInfoName", listing.getName());
        }
        if (listing != null && listing.getVersion() != null && !listing.getVersion().equals(version(server))) {
            dvara.put("serverInfoVersion", listing.getVersion());
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(REGISTRY_META, registry);
        meta.put(DVARA_META, dvara);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("server", detail);
        response.put("_meta", meta);
        return response;
    }

    /**
     * The server's own address, {@code <mcpUrl>/<serverId>} with the id encoded as one path segment; the
     * workspace's {@code mcpUrl} when the id cannot be one ({@link McpServerAddress#addressable}).
     */
    static String serverUrl(String mcpUrl, String serverId) {
        if (!McpServerAddress.addressable(serverId)) {
            return mcpUrl;
        }
        return mcpUrl + "/" + org.springframework.web.util.UriUtils.encodePathSegment(serverId,
                java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * The gateway's endpoint as a streamable-HTTP remote, with the one header a client must send: its key or token,
     * as a secret the client asks the user for. The value is a template; the gateway never fills it in.
     */
    private static Map<String, Object> remote(String mcpUrl) {
        Map<String, Object> variable = new LinkedHashMap<>();
        variable.put("description", "A DVARA API key or access token for this workspace");
        variable.put("isRequired", true);
        variable.put("isSecret", true);
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("name", "Authorization");
        header.put("description", "The credential the gateway checks on every MCP request");
        header.put("value", "Bearer {dvara_credential}");
        header.put("isRequired", true);
        header.put("isSecret", true);
        header.put("variables", Map.of("dvara_credential", variable));
        Map<String, Object> remote = new LinkedHashMap<>();
        remote.put("type", "streamable-http");
        remote.put("url", mcpUrl);
        remote.put("headers", List.of(header));
        return remote;
    }

    private static List<String> toolNames(List<McpToolDefinition> catalog) {
        List<String> names = new ArrayList<>();
        if (catalog == null) {
            return names;
        }
        for (McpToolDefinition tool : catalog) {
            if (names.size() >= MAX_TOOLS) {
                break;
            }
            if (tool != null && tool.getName() != null && !tool.getName().isBlank()) {
                names.add(tool.getName());
            }
        }
        return names;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
