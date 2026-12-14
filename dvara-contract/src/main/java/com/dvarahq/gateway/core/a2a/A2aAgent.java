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
package com.dvarahq.gateway.core.a2a;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A registered A2A peer agent — the A2A plane's analogue of {@code McpServer}: the
 * "address book" entry that tells DVARA which agent exists, where to reach it, what
 * it can do, and how to authenticate. Workspace-scoped (every query filters
 * {@code workspace_id}); {@link #agentId} is a human-readable slug, unique per workspace.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class A2aAgent {

    /** Surrogate UUID primary key. */
    private String id;

    /** Human-readable slug, unique within a workspace — how a hop selects the target. */
    private String agentId;

    /** Owning workspace (row-level isolation key). */
    private String workspaceId;

    /** Base URL of the peer agent's A2A endpoint. */
    private String endpointUrl;

    /**
     * The peer's A2A Agent Card (skills, capabilities, security schemes) as fetched from
     * its {@code /.well-known/agent-card.json}. Stored as JSONB; cached here for the skills
     * allow-list and discovery passthrough. The control plane reads it when the agent is saved and on Refresh card.
     */
    private Map<String, Object> agentCard;

    /**
     * When the cached {@link #agentCard} was last fetched from the peer. Drives the
     * discovery TTL — a card older than {@code a2a.discovery.card-ttl-seconds} is re-fetched
     * on the next discovery call. Null = never fetched (fetch on first discovery).
     */
    private Instant cardFetchedAt;

    /**
     * Per-workspace skills allow-list. When non-empty, the discovery endpoint advertises
     * only the peer's skills whose {@code id} is in this list (default-allow when empty/null —
     * the whole card's skills are advertised). Because the agent row is workspace-scoped, this is
     * effectively a per-workspace view of the peer's capabilities.
     */
    private List<String> skillsAllowList;

    /** Security scheme DVARA uses to authenticate to the peer (dispatches on it). */
    private A2aAuthScheme authScheme;

    /**
     * Which OAuth 2.0 flow the stored credential comes from, for an {@link A2aAuthScheme#OAUTH2}
     * peer. Null = not recorded (a row from or a non-OAuth scheme). Implicit and Password
     * are deprecated in A2A v1.0 and refused at registration and on the outbound hop.
     */
    private A2aOAuthFlow oauthFlow;

    /**
     * The Authorization Code credential was obtained with PKCE (RFC 7636). A peer whose card sets
     * {@code pkceRequired} refuses a STORED Authorization Code row without it.
     */
    private boolean oauthPkce;

    /**
     * The A2A v1.0 {@code tenant} DVARA sends to this peer: a peer-side routing value, for an endpoint
     * that serves several agents. Null = the card interface's default, or none. Never the workspace id, and
     * never taken from the caller's request (see {@link A2aTenants}).
     */
    private String peerTenant;

    /**
     * The agent's workload identity: a SPIFFE ID ({@code spiffe://…}) or a WIMSE workload URI, set by the
     * operator. A delegation block whose {@code iss}, {@code sub} or {@code aud} holds this exact string names this
     * agent (design § 7.1). It chooses the row only; the verify key is still {@link #agentPublicKey}. Null when the
     * agent has none. Unique within a workspace.
     */
    private String workloadIdentity;

    /** Pointer to the peer credential (vault path / secret name); resolved via {@code SecretProvider}. */
    private String credentialRef;

    /**
     * Obtain the peer credential from the peer's token endpoint with the OAuth 2.0 client credentials grant,
     * instead of a stored token. Only for an {@code OAUTH2} or {@code OPENID_CONNECT} agent with {@code STORED} auth,
     * and never together with {@link #credentialRef}: a token that cannot be obtained refuses the hop. Holds no secret
     * (the client secret is a credential reference). Null when not used.
     */
    private com.dvarahq.gateway.core.oauth.UpstreamOAuth upstreamOAuth;

    /**
     * For an {@link A2aAuthScheme#AWS_SIGV4} agent: the region and service every request is signed for, and
     * whether the access key is the stored {@link #credentialRef} or the gateway's own AWS identity. Holds no secret.
     * Null for every other scheme.
     */
    private com.dvarahq.gateway.core.aws.UpstreamSigV4 upstreamSigV4;

    /**
     * Set when the agent is not an A2A peer but an agent runtime the gateway fronts (LangGraph): the gateway
     * takes A2A from the caller and calls the runtime's own API at {@link #endpointUrl}. Null for every A2A peer.
     */
    private com.dvarahq.gateway.core.a2a.runtime.A2aAgentRuntime runtime;

    /** Whether a hop exchanges the caller's token at the peer's token endpoint (RFC 8693). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean usesTokenExchange() {
        return authMode == A2aAuthMode.DELEGATED && upstreamOAuth != null && upstreamOAuth.isTokenExchange();
    }

    /** Whether every request to the peer is signed with SigV4. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean usesUpstreamSigV4() {
        return authScheme == A2aAuthScheme.AWS_SIGV4;
    }

    /** Whether the peer credential comes from a token endpoint. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean usesUpstreamOAuth() {
        // A STORED agent with a token exchange setting is caught here too: the rules refuse it before any token.
        return authMode != A2aAuthMode.DELEGATED && upstreamOAuth != null && !upstreamOAuth.isEmpty();
    }

    /**
     * Operator-pinned public verify key for this agent's identity (X.509 SubjectPublicKeyInfo PEM,
     * or a JWK) — the trust anchor for that change signed-Agent-Card verification and, later, the root of the
     * that change cryptographic delegation chain (the ADR's "delegation public key" — one agent identity key
     * verifies both its signed card and the delegation blocks it issues). Nullable: absent → the card
     * can still be {@code SELF_SIGNED} against its own embedded key, but not {@code VERIFIED}.
     */
    private String agentPublicKey;

    /**
     * Trust state of the peer's signed Agent Card at last fetch — the persisted snapshot the
     * Console/registry surfaces. {@code null} until first discovery. Live enforcement re-verifies the
     * card being served; this is the registry-row signal.
     */
    private A2aCardTrustState cardTrustState;

    /**
     * How this row's auth disagrees with the peer's Agent Card, as last checked: when the agent was saved,
     * and each time a gateway fetched the card. Null when they agree, or when no card has been read. A warning for
     * the control plane; the hop still uses the row's scheme.
     */
    private String authSchemeFinding;

    /**
     * The operator chose to save this agent although its Agent Card offers no binding DVARA speaks (JSON-RPC
     * at A2A 0.3 or 1.0, HTTP+JSON at 1.0; gRPC is not supported). Without it such a save is refused. It changes
     * nothing at hop time: a hop to the agent is still refused with {@code A2A_PEER_PROTOCOL_UNSUPPORTED} while the
     * card offers nothing usable. The control plane only; exported and imported, never in the config bundle.
     */
    private boolean bindingOverride;

    /** STORED (resolve {@link #credentialRef}) or DELEGATED (forward the caller's OBO token). */
    private A2aAuthMode authMode;

    /**
     * For a {@code DELEGATED} agent, the operator's explicit choice to send the caller's own token to the peer
     * unchanged. A DELEGATED agent either exchanges the caller's token ({@link #upstreamOAuth} with the
     * {@code TOKEN_EXCHANGE} grant) or has this set; one with neither is refused. Always false for a {@code STORED} agent.
     */
    private boolean delegatedPassthrough;

    /**
     * The operator allows the gateway to fetch the key set a signature on this peer's Agent Card names in
     * its {@code jku}. Off by default: a {@code jku} is then never fetched. On, it is fetched only when no key is pinned,
     * only from the registered endpoint's origin, and only through the egress check; a key from it makes a card
     * {@code SELF_SIGNED}, never {@code VERIFIED} (docs/adr/A2A-SERVED-CARD-SIGNING.md). The config bundle carries it
     * ({@code jf}).
     */
    private boolean cardKeySetFetch;

    /**
     * Where this agent's Agent Card is read from, when the operator gave it: an address on the endpoint's own
     * origin (same scheme, host and port), for a peer that serves its card neither at the host's well-known path nor
     * under the endpoint's path. Null means the two built-in locations ({@link A2aCardLocations}). When set it is the
     * only address read, by the gateway, the reachability check and Refresh card alike. The config bundle carries it
     * ({@code cu}, only when set); export and import carry it.
     */
    private String cardUrl;

    /**
     * The person or team that looks after this agent entry. Free text, not a user id: an owner who leaves the
     * company must not take the record with them. Null when nobody has said. The control plane only; the gateway never
     * reads it and the config bundle does not carry it.
     */
    private String owner;

    /** How to reach {@link #owner}: an email address, a chat channel or an on-call rota. Free text. */
    private String ownerContact;

    /**
     * Free-form labels for grouping agents, the shape {@code McpServer.tags} has. The config bundle
     * carries them ({@code tg}, only when set), for the gateway's ARD manifest; nothing enforces them.
     */
    private List<String> tags;

    /**
     * The catalog entry this agent was registered from; null when it was registered by hand. The control plane only:
     * the config bundle does not carry it.
     */
    private A2aAgentProvenance provenance;

    /**
     * What the agent's cached card says about it, for the gateway's discovery endpoints: name, description,
     * version, skill ids and trust state. Never stored: the control plane derives it from {@link #agentCard} when it publishes
     * the bundle ({@code dl}), and a gateway reads it from there. Never exported.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.dvarahq.gateway.core.registry.RegistryListing listing;

    /**
     * The last reachability check, as the control plane saw it; null when the agent was never checked. Written only by
     * {@link A2aAgentRepository#recordReachability}, never by {@link A2aAgentRepository#save}, so an edit or an import
     * cannot put an old result back. The control plane only: never in an export or the config bundle.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private A2aReachability reachability;

    /**
     * The A2A version and binding the gateway uses for this peer, chosen from its Agent Card when a hop
     * resolves the agent. Per request: set on the copy the hop holds, never stored, exported or put in the bundle.
     * Null until a hop chooses it, which reads as 0.3 over JSON-RPC.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private A2aPeerProtocol peerProtocol;

    /**
     * The product that manages this entry, or null when people manage it. {@code agentworks} means an agent runtime
     * registered it through the registry API: its endpoint, card address, pinned key and skills change only there,
     * and the A2A agent pages show them read-only. A save that leaves it null keeps the stored value. The control plane
     * only: the config bundle does not carry it.
     */
    private String managedBy;

    /**
     * What the registry API was told about the agent: name, description, auth scheme and source. Null for an
     * agent added any other way. A save that leaves it null keeps the stored value. The control plane only.
     */
    private A2aAgentRegistration registration;

    /**
     * The agent runtimes that serve this agent, from the config bundle ({@code rts}); null or empty when
     * none is listed, and the gateway then calls {@link #endpointUrl} as before. A new task goes to any runtime that is
     * not draining, and a follow-up to the runtime that holds the task. Bundle only: the control plane works it out from the
     * runtimes' heartbeats when it publishes, and never stores or exports it.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.util.List<com.dvarahq.gateway.core.a2a.routing.A2aServingRuntime> servingRuntimes;

    /**
     * Set on an entry the config bundle lists because a grant lets this workspace call another workspace's
     * agent ({@code gr}). Bundle only, never stored or exported.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.dvarahq.gateway.core.a2a.routing.A2aGrantedFrom grantedFrom;

    /**
     * The runtime a hop's copy of the agent was pointed at. Per request: set on the copy a hop holds, never
     * stored, exported or put in the bundle. Null for an agent whose bundle entry lists no runtimes.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String routedRuntimeId;

    /** Whether the config bundle lists runtimes for this agent. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean routesByRuntime() {
        return servingRuntimes != null && !servingRuntimes.isEmpty();
    }

    /**
     * The key a card cache keeps this agent's card under within its workspace: the agent id, and for a copy
     * pointed at one runtime, that runtime too, since each runtime serves its card at its own address.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String cardCacheKey() {
        return routedRuntimeId == null ? agentId : agentId + "@runtime:" + routedRuntimeId;
    }

    /** The {@link #managedBy} value of an entry an agent runtime registered. */
    public static final String MANAGED_BY_AGENTWORKS = "agentworks";

    /** Whether an agent runtime manages this entry. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isManagedByAgentWorks() {
        return MANAGED_BY_AGENTWORKS.equals(managedBy);
    }

    /**
     * Who may use this entry: groups, users, calling agents and API keys (contract C4). Null or empty is no
     * restriction. The gateway checks it on every call; the config bundle carries it ({@code aw}, only when set).
     * Governance, so it stays editable on an entry another product manages.
     */
    private com.dvarahq.gateway.core.registry.AllowedCallers allowedUsers;

    /** Lifecycle status. */
    private A2aAgentStatus status;

    /** Optimistic version counter, bumped on each save. */
    private int version;

    private Instant createdAt;
    private Instant updatedAt;

    /**
     * True when the endpoint is http://. The gateway sends such an agent nothing unless the development
     * escape hatch is on; the control plane's pages mark it. Derived, so never written to an export or the bundle.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isPlaintextEndpoint() {
        return A2aEndpointTransport.isPlaintext(endpointUrl);
    }
}
