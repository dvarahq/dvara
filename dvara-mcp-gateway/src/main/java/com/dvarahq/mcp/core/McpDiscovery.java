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
package com.dvarahq.mcp.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The gateway's answer to MCP {@code server/discover}.
 *
 * <p>{@code server/discover} answers "what can this server do" in one call. Through a governed proxy the honest
 * answer is not an upstream's: the workspace's servers, a virtual server's composition and the tool poisoning scan
 * all narrow what the caller can use. So the gateway never forwards the method. It answers with its own versions,
 * its own identity and instructions, and only the capabilities the calling workspace can use: {@code tools} when it
 * has at least one tool to call, and the extensions its allow-list grants. No tool, and no upstream's identity or
 * instructions, is named. This is the shape the A2A plane took for Agent Cards: a filtered view, not a relay.
 */
public final class McpDiscovery {

    /**
     * The stateless revision: no {@code initialize}, no session, every request carries its own version and
     * client capabilities in {@code _meta}. A request on it is served by the rules of {@code McpStatelessCore}.
     */
    public static final String STATELESS_PROTOCOL_VERSION = "2026-07-28";

    /**
     * The revisions with an {@code initialize} handshake that the gateway implements, newest first.
     * {@code DvaraNativeMcpHandler} explains the choice. {@code initialize} agrees only these: the stateless revision
     * has no handshake to agree it on.
     */
    public static final List<String> HANDSHAKE_PROTOCOL_VERSIONS = List.of("2025-11-25", "2025-06-18");

    /**
     * Every revision the gateway serves, newest first: the stateless one and the handshake ones.
     * {@code server/discover} lists these, and a version outside them is refused with MCP's
     * {@code UnsupportedProtocolVersionError}, which lists them too, so the two cannot disagree.
     */
    public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = java.util.stream.Stream.concat(
            java.util.stream.Stream.of(STATELESS_PROTOCOL_VERSION), HANDSHAKE_PROTOCOL_VERSIONS.stream()).toList();

    /** The operation name, on both the native endpoint and the REST surface. */
    public static final String METHOD = "server/discover";
    /** The name the gateway gives itself in {@code initialize} and {@code server/discover}. */
    public static final String SERVER_NAME = "dvara-mcp-gateway";
    public static final String INSTRUCTIONS = "DVARA MCP governance gateway — every tool call is policy-checked, "
            + "PII-scanned, audited, and budget-governed.";
    public static final String SERVER_INFO_META = "io.modelcontextprotocol/serverInfo";

    private McpDiscovery() {
    }

    /**
     * A {@code DiscoverResult}.
     *
     * @param supportedVersions the protocol revisions the gateway implements
     * @param tools             whether the caller has at least one tool it can call
     * @param extensions        the extensions granted to the caller; null or empty adds none
     * @param serverVersion     the gateway's version
     */
    public static Map<String, Object> result(List<String> supportedVersions, boolean tools,
                                             Map<String, Object> extensions, String serverVersion) {
        return result(supportedVersions, tools, false, extensions, serverVersion);
    }

    /**
     * A {@code DiscoverResult} that can also offer resources, prompts and completions.
     *
     * @param serverFeatures whether to offer {@code resources}, {@code prompts} and {@code completions}, as
     *                       {@code initialize} does: the native endpoint serves them from the workspace's servers
     */
    public static Map<String, Object> result(List<String> supportedVersions, boolean tools, boolean serverFeatures,
                                             Map<String, Object> extensions, String serverVersion) {
        return result(supportedVersions, tools, false, serverFeatures, extensions, serverVersion);
    }

    /**
     * A {@code DiscoverResult} that can also state list changes.
     *
     * @param toolsListChanged whether a {@code subscriptions/listen} stream on this endpoint reports changes to the
     *                         caller's lists, so {@code tools.listChanged} is {@code true}, and, with
     *                         {@code serverFeatures}, {@code prompts.listChanged}, {@code resources.listChanged} and
     *                         {@code resources.subscribe}
     */
    public static Map<String, Object> result(List<String> supportedVersions, boolean tools, boolean toolsListChanged,
                                             boolean serverFeatures, Map<String, Object> extensions,
                                             String serverVersion) {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        if (tools) {
            // True only where a subscriptions/listen stream delivers the change (MCP 2026-07-28 on /mcp).
            // Elsewhere false: a request on a handshake revision has no stream to push on.
            capabilities.put("tools", Map.of("listChanged", toolsListChanged));
        }
        if (serverFeatures) {
            // The stream also reports prompt-list, resource-list and resource changes, read from the upstream
            // servers as the caller. Where there is no stream (initialize, the handshake revisions) all stay false.
            capabilities.put("resources", Map.of("subscribe", toolsListChanged, "listChanged", toolsListChanged));
            capabilities.put("prompts", Map.of("listChanged", toolsListChanged));
            capabilities.put("completions", Map.of());
        }
        if (extensions != null && !extensions.isEmpty()) {
            capabilities.put("extensions", extensions);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resultType", "complete");
        result.put("supportedVersions", List.copyOf(supportedVersions));
        result.put("capabilities", capabilities);
        result.put("_meta", Map.of(SERVER_INFO_META, Map.of("name", SERVER_NAME, "version", serverVersion)));
        result.put("instructions", INSTRUCTIONS);
        return result;
    }

    /** The capability names in a result, for its audit record. */
    @SuppressWarnings("unchecked")
    public static List<String> capabilityNames(Map<String, Object> result) {
        return result.get("capabilities") instanceof Map<?, ?> c
                ? ((Map<String, Object>) c).keySet().stream().toList() : List.of();
    }

    /** This jar's implementation version, or {@code "unknown"}: what a surface with no build information reports. */
    public static String jarVersion() {
        Package pkg = McpDiscovery.class.getPackage();
        String fromJar = pkg == null ? null : pkg.getImplementationVersion();
        return fromJar != null && !fromJar.isBlank() ? fromJar : "unknown";
    }
}
