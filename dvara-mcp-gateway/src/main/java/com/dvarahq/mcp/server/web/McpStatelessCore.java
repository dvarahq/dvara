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

import com.dvarahq.mcp.core.McpDiscovery;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The rules of MCP's stateless revision, {@code 2026-07-28}, on {@code /mcp}.
 *
 * <p>No Java MCP SDK release speaks this revision (2.0.1 stops at {@code 2025-11-25}), so the gateway applies it
 * itself. The SDK still frames JSON-RPC; this class holds what the revision changes:
 * <ul>
 *   <li><b>Which era a request is in.</b> A request is on the stateless revision when its
 *       {@code MCP-Protocol-Version} header names it, or, with no header, when its {@code _meta} names a version that
 *       is not a handshake one. Anything else is served as before: an {@code initialize} still opens a handshake
 *       revision, as the specification lets a server serve both eras on one endpoint.</li>
 *   <li><b>What a request must carry.</b> {@code _meta} with {@code io.modelcontextprotocol/protocolVersion} and
 *       {@code io.modelcontextprotocol/clientCapabilities}; without them it is malformed ({@code -32602}, HTTP 400).
 *       {@code clientInfo} is optional.</li>
 *   <li><b>Which methods are gone.</b> {@code initialize}, {@code ping}, {@code logging/setLevel},
 *       {@code resources/subscribe} and {@code resources/unsubscribe}. A method the gateway does not serve is
 *       {@code -32601} with HTTP 404.</li>
 *   <li><b>What a result carries.</b> {@code resultType}, the gateway's identity in {@code _meta}, and, on the
 *       cacheable results, {@code ttlMs} and {@code cacheScope}.</li>
 *   <li><b>Which error codes are allowed.</b> {@code -32002} must not be sent on this revision.</li>
 * </ul>
 * Nothing here is kept between requests: every answer is decided from the request alone, so any pod can serve it.
 */
public final class McpStatelessCore {

    /** The stateless revision. */
    public static final String REVISION = McpDiscovery.STATELESS_PROTOCOL_VERSION;
    /** The stateless revisions the gateway serves. */
    public static final Set<String> STATELESS_VERSIONS = Set.of(REVISION);

    public static final String META_VERSION = "io.modelcontextprotocol/protocolVersion";
    public static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    public static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";

    /** MCP's error codes for this revision (the {@code -32020} to {@code -32099} range is MCP's own). */
    public static final int HEADER_MISMATCH = -32020;
    public static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;
    public static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;
    public static final int INVALID_PARAMS = -32602;
    public static final int METHOD_NOT_FOUND = -32601;
    /** Resource not found before this revision; it must not be sent on it. */
    static final int LEGACY_RESOURCE_NOT_FOUND = -32002;

    /** Methods the revision removed. */
    public static final Set<String> REMOVED_METHODS = Set.of(McpSchema.METHOD_INITIALIZE, McpSchema.METHOD_PING,
            McpSchema.METHOD_LOGGING_SET_LEVEL, McpSchema.METHOD_RESOURCES_SUBSCRIBE,
            McpSchema.METHOD_RESOURCES_UNSUBSCRIBE);

    /** The methods whose complete results must carry {@code ttlMs} and {@code cacheScope}. */
    public static final Set<String> CACHEABLE_METHODS = Set.of(McpDiscovery.METHOD, McpSchema.METHOD_TOOLS_LIST,
            McpSchema.METHOD_PROMPT_LIST, McpSchema.METHOD_RESOURCES_LIST, McpSchema.METHOD_RESOURCES_TEMPLATES_LIST,
            McpSchema.METHOD_RESOURCES_READ);

    /** The methods that must carry {@code Mcp-Name}. */
    public static final Set<String> NAMED_METHODS = Set.of(McpSchema.METHOD_TOOLS_CALL,
            McpSchema.METHOD_RESOURCES_READ, McpSchema.METHOD_PROMPT_GET,
            // The Tasks extension's methods carry the task id in Mcp-Name.
            com.dvarahq.mcp.core.tasks.McpTasks.GET, com.dvarahq.mcp.core.tasks.McpTasks.UPDATE,
            com.dvarahq.mcp.core.tasks.McpTasks.CANCEL);

    /**
     * The {@code ttlMs} of a result shaped without a cache policy: {@code 0}, so the client asks again each time. The
     * servlet passes the one {@link McpCachePolicy} decides.
     */
    public static final long TTL_MS = 0;
    /** Who may cache a cacheable result: only the caller, never a shared cache. Every list is per workspace. */
    public static final String CACHE_SCOPE = McpCachePolicy.PRIVATE;

    private McpStatelessCore() {
    }

    /**
     * Whether a request is on the stateless revision.
     *
     * @param headerVersion the {@code MCP-Protocol-Version} header, or {@code null} when absent
     * @param params        the request's {@code params}
     */
    public static boolean isStateless(String headerVersion, Object params) {
        if (headerVersion != null) {
            return STATELESS_VERSIONS.contains(headerVersion);
        }
        Object metaVersion = meta(params).get(META_VERSION);
        return metaVersion != null && !McpDiscovery.HANDSHAKE_PROTOCOL_VERSIONS.contains(String.valueOf(metaVersion));
    }

    /** The request's {@code _meta}, or an empty map. */
    static Map<?, ?> meta(Object params) {
        return params instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> m ? m : Map.of();
    }

    /**
     * What is missing from a stateless request's {@code _meta}, as a sentence for the caller, or {@code null} when it
     * carries what the revision requires.
     */
    public static String missingMeta(Object params) {
        if (!(params instanceof Map<?, ?> p) || !(p.get("_meta") instanceof Map<?, ?> meta)) {
            return "The request has no _meta. MCP " + REVISION + " requires " + META_VERSION + " and "
                    + META_CLIENT_CAPABILITIES + " in params._meta on every request.";
        }
        if (!(meta.get(META_VERSION) instanceof String version) || version.isBlank()) {
            return "params._meta has no " + META_VERSION + ". MCP " + REVISION + " requires it on every request.";
        }
        if (!(meta.get(META_CLIENT_CAPABILITIES) instanceof Map<?, ?>)) {
            return "params._meta has no " + META_CLIENT_CAPABILITIES + " object. MCP " + REVISION
                    + " requires it on every request; send {} when the client declares none.";
        }
        return null;
    }

    /**
     * A header value as sent, or decoded when it uses MCP's Base64 form {@code =?base64?<value>?=}. {@code null} when
     * the Base64 form is not valid, so the caller refuses the header. The same strict decoding as the
     * {@code Mcp-Param-*} headers: the padding must be there, and the bytes must be UTF-8.
     */
    public static String decodeHeaderValue(String value) {
        return com.dvarahq.mcp.core.upstream.McpParamHeaders.decode(value);
    }

    /** The HTTP status for an answer on this revision: 404 for a method not found, 400 for MCP's request errors. */
    public static int httpStatus(JSONRPCResponse answer) {
        if (answer == null || answer.error() == null) {
            return 200;
        }
        return switch (answer.error().code()) {
            case METHOD_NOT_FOUND -> 404;
            case HEADER_MISMATCH, MISSING_REQUIRED_CLIENT_CAPABILITY, UNSUPPORTED_PROTOCOL_VERSION -> 400;
            default -> 200;
        };
    }

    /**
     * An answer as this revision shapes it. A result gets {@code resultType} ({@code complete} unless the server said
     * otherwise), the gateway's identity in {@code _meta}, and, when it is a complete result of a cacheable method,
     * {@code ttlMs} and {@code cacheScope}. An error with {@code -32002} gets the code the revision uses instead:
     * {@code -32602} for a resource that does not exist, else {@code -32000}; its message and data are kept.
     */
    public static JSONRPCResponse shape(String method, JSONRPCResponse answer, McpJsonMapper json,
                                        String serverVersion) {
        return shape(method, answer, json, serverVersion, TTL_MS);
    }

    /**
     * {@link #shape(String, JSONRPCResponse, McpJsonMapper, String)} with the {@code ttlMs} {@link McpCachePolicy}
     * decided for this request. A negative value is given as {@code 0}: the revision says a server "MUST
     * provide a {@code ttlMs} value that is {@code >= 0}".
     */
    @SuppressWarnings("unchecked")
    public static JSONRPCResponse shape(String method, JSONRPCResponse answer, McpJsonMapper json,
                                        String serverVersion, long ttlMs) {
        if (answer == null) {
            return null;
        }
        if (answer.error() != null) {
            JSONRPCError error = answer.error();
            if (error.code() != LEGACY_RESOURCE_NOT_FOUND) {
                return answer;
            }
            int code = McpSchema.METHOD_RESOURCES_READ.equals(method) ? INVALID_PARAMS : -32000;
            return JSONRPCResponse.error(answer.id(), new JSONRPCError(code, error.message(), error.data()));
        }
        Map<String, Object> result = answer.result() instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : answer.result() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(json.convertValue(answer.result(), Map.class));
        result.putIfAbsent("resultType", "complete");
        Map<String, Object> meta = result.get("_meta") instanceof Map<?, ?> existing
                ? new LinkedHashMap<>((Map<String, Object>) existing) : new LinkedHashMap<>();
        meta.putIfAbsent(McpDiscovery.SERVER_INFO_META,
                Map.of("name", McpDiscovery.SERVER_NAME, "version", serverVersion));
        result.put("_meta", meta);
        if ("complete".equals(result.get("resultType")) && CACHEABLE_METHODS.contains(method)) {
            // The gateway's own hints, never an upstream's: what a caller may cache is the gateway's decision. An
            // upstream's ttlMs only bounds it (McpCachePolicy), and the scope is always private.
            result.put("ttlMs", Math.max(0L, ttlMs));
            result.put("cacheScope", CACHE_SCOPE);
        }
        return JSONRPCResponse.result(answer.id(), result);
    }
}
