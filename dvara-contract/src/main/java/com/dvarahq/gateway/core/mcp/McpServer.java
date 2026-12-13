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
package com.dvarahq.gateway.core.mcp;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class McpServer {

    private String id;
    private String serverId;
    private String workspaceId;
    private McpTransport transport;
    private String url;
    private String credentialRef;
    /** STORED (resolve credentialRef) or DELEGATED (forward the caller's token). Default STORED. */
    private McpAuthMode authMode;

    /**
     * for a {@code DELEGATED} server, the operator's explicit choice to send the caller's own token to the
     * server unchanged. A DELEGATED server either exchanges the caller's token ({@code upstreamAuth.oauth} with the
     * {@code TOKEN_EXCHANGE} grant) or has this set; one with neither is refused, so forwarding a caller's token is
     * never a quiet default. Always false for a {@code STORED} server.
     */
    private boolean delegatedPassthrough;

    /**
     * The authorization server that issues this server's credentials, by its exact issuer identifier.
     * When set, the credential sent upstream — stored or delegated — must be a JWT whose {@code iss} is this
     * value, or the call is refused before it leaves the gateway. Null binds nothing, as before.
     */
    private String credentialIssuer;

    /**
     * how the server is contained, as the owner declared it. Declared, not verified. Null when nothing was
     * declared: {@link McpContainment#effective} then gives {@code gateway-child} for a STDIO server and {@code none}
     * for any other. The config bundle carries it ({@code cn}, only when set), and each tool call's audit record
     * carries the effective value.
     */
    private McpContainment containment;
    private List<String> tags;

    /**
     * who may use this entry: groups, users, calling agents and API keys (contract C4). Null or empty is no
     * restriction. The gateway checks it on every call; the config bundle carries it ({@code aw}, only when set).
     * Governance, so it stays editable on an entry another product manages.
     */
    private com.dvarahq.gateway.core.registry.AllowedCallers allowedUsers;


    /**
     * The person or team that looks after this server. Free text, not a user id: an owner who leaves the
     * company must not take the record with them. Null when nobody has said. The control plane only; the gateway never
     * reads it and the config bundle does not carry it.
     */
    private String owner;

    /** How to reach {@link #owner}: an email address, a chat channel or an on-call rota. Free text. */
    private String ownerContact;
    private McpServerStatus status;
    private List<McpToolDefinition> toolCatalog;
    private int version;
    private Instant lastHealthCheck;
    private Instant lastToolSync;
    private Instant createdAt;
    private Instant updatedAt;

    // --- Native MCP protocol fields (Workstream I) ---

    /** Negotiated / last-seen MCP protocol revision (e.g. {@code 2025-06-18}). */
    private String protocolVersion;

    /**
     * The MCP extensions the server declared at its last tool sync, by identifier with its settings object:
     * its {@code server/discover} capabilities on 2026-07-28, else its {@code initialize} result. Empty when it
     * declared none; null when never recorded (not synced since, or not an MCP server).
     */
    private Map<String, Object> declaredExtensions;

    /**
     * The discovery catalog entry this server was registered from; null when it was registered by hand.
     * The control plane only: the gateway never reads it and the config bundle does not carry it.
     */
    private McpServerProvenance provenance;

    /**
     * The {@code serverInfo} name and version the server reported at the sync that pinned it: its first sync,
     * or the last approval. Null until a sync heard one. The control plane only, like {@link #provenance}.
     */
    private McpServerIdentity pinnedIdentity;

    /**
     * what the server reported about itself, for the gateway's discovery endpoints: the pinned
     * {@code serverInfo} name and version. Never stored: the control plane derives it from {@link #pinnedIdentity} when it
     * publishes the bundle ({@code dl}), and a gateway reads it from there. Never exported.
     */
    @JsonIgnore
    private com.dvarahq.gateway.core.registry.RegistryListing listing;

    /**
     * A different {@code serverInfo} a later sync heard, held until it is approved. While it is held the
     * server is quarantined. Null when nothing is held.
     */
    private McpServerIdentity pendingIdentity;

    /**
     * What the server is pinned to beyond what it reports: for a STDIO server, a fingerprint of what its
     * command runs; for an HTTP server, the TLS public key a person set. The config bundle carries the pins, because
     * a gateway checks them before it starts the process or as it connects.
     */
    private McpServerPins pins;

    /**
     * What a start or a connection found instead of {@link #pins}, held until it is approved. While it is held
     * the server is quarantined. Null when nothing is held. The control plane only.
     */
    private McpServerPins pendingPins;

    /**
     * Tools a later sync found that the stored catalog did not list, held until someone approves them. Only
     * when the workspace turns the hold on ({@code mcp.tools.hold-new}). They are not in {@link #toolCatalog}, so they
     * are not listed and a call to one is refused as an unknown tool. Each is pinned ({@code definitionHash}) as it
     * was read. The server is not quarantined for them. Null when nothing is held. The control plane only: the config
     * bundle does not carry them.
     */
    private List<McpToolDefinition> pendingTools;

    /** Session handling mode for native transports (default {@code STATELESS}). */
    private McpSessionMode sessionMode;

    /** {@code STDIO} transport: executable to launch the local MCP server subprocess. */
    private String command;

    /** {@code STDIO} transport: arguments passed to {@link #command}. */
    private List<String> args;

    /** {@code STDIO} transport: environment variables for the subprocess. */
    private Map<String, String> env;

    /**
     * Streamable-HTTP / SSE transport: the upstream MCP endpoint path (default
     * {@code /mcp}). Combined with {@link #url} to locate the single MCP endpoint.
     */
    private String endpointPath;

    // --- REST_BRIDGE transport fields (C1) ---

    /**
     * {@code REST_BRIDGE} transport: the inline OpenAPI document (JSON or YAML) for the
     * upstream REST API. DVARA synthesizes MCP tools from it; {@link #url} is the API's
     * base URL and {@link #credentialRef} resolves the API key / bearer token.
     */
    private String openApiSpec;

    /**
     * {@code REST_BRIDGE} transport: the HTTP header the resolved credential is injected
     * into on {@code tools/call}. When null, defaults to {@code Authorization: Bearer <cred>};
     * when set (e.g. {@code X-API-Key}), the raw credential is sent as that header's value.
     */
    private String restBridgeAuthHeader;

    // --- Upstream authentication beyond a bearer token ---

    /**
     * Where the credential goes, the extra headers sent with it, and which of the caller's headers are passed on.
     * Null sends {@code Authorization: Bearer <credential>} and nothing else, as before. Holds no secret. The config
     * bundle carries it.
     */
    private McpUpstreamAuth upstreamAuth;

    /**
     * The extra headers resolved for one call: static values, secrets, the caller's templated values and the
     * caller's forwarded headers. Set by the gateway on a per-call copy of the server, never on a stored or cached
     * one. Never stored, serialized, printed or compared.
     */
    @JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private Map<String, String> callHeaders;

    // --- The two fields above as stored, for the config bundle ---

    /**
     * {@link #restBridgeAuthHeader} as the database stores it, encrypted with
     * {@code dvara.encryption.master-password}; null when it is stored in plain text or not at all.
     *
     * <p>Set by the database repository when it reads a row, and ignored when it writes one. The config
     * bundle carries this rather than encrypting the value again: an encryption uses a random IV, so a
     * value encrypted on every publish would change the bundle's content hash each time and make every
     * gateway fetch a bundle that had not changed. Never serialized.
     */
    @JsonIgnore
    private String storedRestBridgeAuthHeaderCiphertext;

    /** {@link #env} as the database stores it, encrypted; the same rules as the field above. */
    @JsonIgnore
    private String storedEnvCiphertext;

    /**
     * The last tool sync's scan verdict for each tool definition it read, by definition hash: {@code CLEAN},
     * {@code FINDING} or {@code UNREAD} (task 2.14, M7 (a)). A gateway scans the tools it reads; the control plane
     * stores the verdicts here, and an approval of a held change or a held tool needs a {@code CLEAN} verdict for every
     * definition it approves. The control plane's only: never serialized, so it is in no config bundle, job or export.
     */
    @JsonIgnore
    private Map<String, String> scanVerdicts;
}
