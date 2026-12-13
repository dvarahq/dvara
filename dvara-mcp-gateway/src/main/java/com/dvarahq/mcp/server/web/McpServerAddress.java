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

import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One governed MCP server's own gateway address, {@code /mcp/{serverId}}. See
 * {@code docs/adr/REGISTRY-ENTRY-SHAPE.md} § 3.
 *
 * <p>{@code /mcp} serves every server of the caller's workspace, so it names each tool, prompt and resource for its
 * server ({@code serverId__name}, {@code dvara-mcp://serverId/<uri>}). A server's own address serves that server only,
 * so the names are the server's own. It is another door to the same handler and the same governed filter chain:
 * {@link McpServerAddressFilter} forwards the request to {@code /mcp} with the server named in
 * {@link NativeMcpEndpointFilter#SERVER_ATTR}, {@link NativeMcpEndpointFilter} authenticates the caller and refuses a
 * server that is not an ACTIVE server of the caller's workspace, and the handler reads the server from
 * {@link DvaraNativeMcpHandler#SERVER_KEY}. On the way in a name is put in the {@code /mcp} form
 * ({@link #inbound}); on the way out lists hold only that server's entries, under their own names.
 */
public final class McpServerAddress {

    /** The path every per-server address starts with. */
    public static final String PREFIX = NativeMcpServerConfiguration.MCP_ENDPOINT + "/";

    private McpServerAddress() {
    }

    /**
     * The server a request path addresses: the one segment after {@code /mcp/}, or {@code null} when the path is not a
     * per-server address ({@code /mcp} itself, a deeper path such as the REST surface's {@code /mcp/{id}/tools/call} or
     * the registry API's {@code /mcp/v0.1/servers}, or an empty segment).
     *
     * @param path the decoded path within the application
     */
    public static String serverIdOf(String path) {
        if (path == null || !path.startsWith(PREFIX)) {
            return null;
        }
        String rest = path.substring(PREFIX.length());
        return rest.isEmpty() || rest.indexOf('/') >= 0 || ".".equals(rest) || "..".equals(rest) ? null : rest;
    }

    /**
     * Whether a server id can be an address: one path segment. An id with a slash or a backslash, or {@code .} or
     * {@code ..}, cannot; such a server is listed with the workspace's {@code /mcp}.
     */
    public static boolean addressable(String serverId) {
        return serverId != null && !serverId.isBlank() && serverId.indexOf('/') < 0 && serverId.indexOf('\\') < 0
                && !".".equals(serverId) && !"..".equals(serverId);
    }

    /** {@code name} as {@code /mcp} names it for {@code serverId}. */
    static String qualify(String serverId, String name) {
        return serverId + DvaraNativeMcpHandler.NAMESPACE_SEP + name;
    }

    /**
     * A resource URI as {@code /mcp} gives it for {@code serverId}: an MCP App template ({@code ui://…}) in that form,
     * any other URI in {@link NamespacedResourceUri}'s.
     */
    static String qualifyUri(String serverId, String uri) {
        return com.dvarahq.mcp.core.apps.McpApps.isTemplate(uri)
                ? com.dvarahq.mcp.core.apps.McpApps.wrap(serverId, uri)
                : NamespacedResourceUri.wrap(serverId, uri);
    }

    /**
     * The request with the names a caller of the server's own address sends put in the {@code /mcp} form, so the
     * handler routes and governs it exactly as on {@code /mcp}: a tool's or prompt's {@code name}, a resource's
     * {@code uri}, and a completion's {@code ref}. Any other request is returned unchanged.
     */
    @SuppressWarnings("unchecked")
    static JSONRPCRequest inbound(JSONRPCRequest request, String serverId) {
        if (serverId == null || !(request.params() instanceof Map<?, ?> given)) {
            return request;
        }
        Map<String, Object> params = new LinkedHashMap<>((Map<String, Object>) given);
        switch (request.method()) {
            case McpSchema.METHOD_TOOLS_CALL, McpSchema.METHOD_PROMPT_GET -> {
                if (!(params.get("name") instanceof String name)) {
                    return request;
                }
                params.put("name", qualify(serverId, name));
            }
            case McpSchema.METHOD_RESOURCES_READ -> {
                if (!(params.get("uri") instanceof String uri)) {
                    return request;
                }
                params.put("uri", qualifyUri(serverId, uri));
            }
            case McpSchema.METHOD_COMPLETION_COMPLETE -> {
                if (!(params.get("ref") instanceof Map<?, ?> r)) {
                    return request;
                }
                Map<String, Object> ref = new LinkedHashMap<>((Map<String, Object>) r);
                if (McpSchema.PromptReference.TYPE.equals(ref.get("type")) && ref.get("name") instanceof String n) {
                    ref.put("name", qualify(serverId, n));
                } else if (McpSchema.ResourceReference.TYPE.equals(ref.get("type"))
                        && ref.get("uri") instanceof String u) {
                    ref.put("uri", NamespacedResourceUri.wrap(serverId, u));
                } else {
                    return request;
                }
                params.put("ref", ref);
            }
            default -> {
                return request;
            }
        }
        return new JSONRPCRequest(request.jsonrpc(), request.method(), request.id(), params);
    }
}
