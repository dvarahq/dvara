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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which MCP revision a request on {@code /mcp} is on, and what the gateway does when it names none.
 *
 * <p>The gateway serves three revisions side by side ({@link #SUPPORTED}): {@code 2026-07-28}, which has no
 * handshake, and {@code 2025-11-25} and {@code 2025-06-18}, which open with {@code initialize}. A request is
 * classified in this order:
 * <ol>
 *   <li>its {@code MCP-Protocol-Version} header;</li>
 *   <li>else {@code io.modelcontextprotocol/protocolVersion} in its {@code _meta};</li>
 *   <li>else, for {@code initialize}, the revision the handshake agrees ({@link #negotiate});</li>
 *   <li>else it names <b>none</b>.</li>
 * </ol>
 *
 * <p><b>A request that names none</b> is on the handshake era: only {@code _meta} selects 2026-07-28. The older
 * revisions say that a server with no header "and no other way to identify the version ... SHOULD assume protocol
 * version 2025-03-26". The gateway keeps no session, so it has no other way, and assumes {@value #ASSUMED_WHEN_NONE}.
 * The gateway's answers differ by revision on one point only: invalid tool arguments, which {@code 2025-03-26}
 * and {@code 2025-06-18} make a JSON-RPC error and {@code 2025-11-25} onwards a tool result
 * ({@link #invalidArgumentsAreAProtocolError}).
 *
 * <p><b>A version the gateway does not serve</b>, named in the header or in {@code _meta}, is refused with MCP's
 * {@code UnsupportedProtocolVersionError} by {@link McpHeaderGate}. An {@code initialize} that asks for one is not
 * refused: the handshake answers with the newest handshake revision, and the client decides.
 *
 * <p>Each request is counted by revision ({@value #METRIC}). The tag is one of the supported revisions,
 * {@value #NONE} or {@value #UNSUPPORTED}, never the text a caller sent, so the series stay few.
 */
public final class McpProtocolRevisions {

    /** Every revision {@code /mcp} serves, newest first. Removing one is a decision, guarded by a test. */
    public static final List<String> SUPPORTED = McpDiscovery.SUPPORTED_PROTOCOL_VERSIONS;

    /** The revision the older specifications tell a server to assume when a request names none. */
    public static final String ASSUMED_WHEN_NONE = "2025-03-26";

    /** Requests by the revision they are on. */
    public static final String METRIC = "mcp_requests_by_protocol_version_total";
    /** The {@value #METRIC} tag of a request that names no revision. */
    public static final String NONE = "none";
    /** The {@value #METRIC} tag of a request that names a revision the gateway does not serve. */
    public static final String UNSUPPORTED = "unsupported";

    /** The revisions whose invalid tool arguments are a JSON-RPC error, not a tool result. */
    private static final Set<String> ARGS_ERROR_AS_PROTOCOL_ERROR = Set.of(ASSUMED_WHEN_NONE, "2025-06-18");

    /** Where a request's revision came from. */
    public enum Source {
        HEADER("header"), META("meta"), INITIALIZE("initialize"), NONE("none");

        private final String label;

        Source(String label) {
            this.label = label;
        }

        /** As written in the audit record. */
        public String label() {
            return label;
        }
    }

    /**
     * A request's revision.
     *
     * @param revision the revision it names, as sent; {@code null} when it names none
     * @param source   where the revision came from
     */
    public record Classification(String revision, Source source) {

        /** Whether the gateway serves the revision; a request that names none is served. */
        public boolean supported() {
            return revision == null || SUPPORTED.contains(revision);
        }

        /** The {@value #METRIC} tag: the revision, {@value #NONE} or {@value #UNSUPPORTED}. */
        public String tag() {
            return revision == null ? NONE : supported() ? revision : UNSUPPORTED;
        }
    }

    private McpProtocolRevisions() {
    }

    /**
     * The revision a request is on.
     *
     * @param headerVersion the {@code MCP-Protocol-Version} header, or {@code null} when absent or blank
     * @param method        the JSON-RPC method
     * @param params        the request's {@code params}
     */
    public static Classification classify(String headerVersion, String method, Object params) {
        if (headerVersion != null && !headerVersion.isBlank()) {
            return new Classification(headerVersion.trim(), Source.HEADER);
        }
        if (McpStatelessCore.meta(params).get(McpStatelessCore.META_VERSION) instanceof String version
                && !version.isBlank()) {
            return new Classification(version, Source.META);
        }
        if (McpSchema.METHOD_INITIALIZE.equals(method)) {
            Object requested = params instanceof Map<?, ?> p ? p.get("protocolVersion") : null;
            return new Classification(negotiate(requested instanceof String s ? s : null), Source.INITIALIZE);
        }
        return new Classification(null, Source.NONE);
    }

    /**
     * The revision {@code initialize} agrees, as the handshake revisions require: <i>"If the server supports the
     * requested protocol version, it MUST respond with the same version. Otherwise, the server MUST respond with
     * another protocol version it supports. This SHOULD be the latest version supported by the server."</i> So a
     * handshake revision is echoed, and anything else, blank included, gets the newest handshake revision.
     * {@code 2026-07-28} has no handshake, so it is not agreed here either.
     */
    public static String negotiate(String requested) {
        if (requested != null && McpDiscovery.HANDSHAKE_PROTOCOL_VERSIONS.contains(requested)) {
            return requested;
        }
        return McpDiscovery.HANDSHAKE_PROTOCOL_VERSIONS.get(0);
    }

    /**
     * Whether invalid tool arguments are a JSON-RPC error ({@code -32602}) on this revision rather than a tool result
     * with {@code isError}. {@code 2025-03-26} and {@code 2025-06-18} list them among protocol errors; {@code 2025-11-25}
     * made them a tool execution error, so a model can read which argument was wrong. A request that names no
     * revision is on the one assumed ({@value #ASSUMED_WHEN_NONE}).
     */
    public static boolean invalidArgumentsAreAProtocolError(String revision) {
        return ARGS_ERROR_AS_PROTOCOL_ERROR.contains(revision != null ? revision : ASSUMED_WHEN_NONE);
    }

    /** Counts one request under its revision. Without a registry nothing is counted. */
    public static void count(MeterRegistry registry, Classification classification) {
        if (registry == null) {
            return;
        }
        Counter.builder(METRIC)
                .description("MCP requests on /mcp by the protocol revision they are on: a served revision, "
                        + NONE + " or " + UNSUPPORTED)
                .tag("revision", classification.tag())
                .register(registry)
                .increment();
    }
}
