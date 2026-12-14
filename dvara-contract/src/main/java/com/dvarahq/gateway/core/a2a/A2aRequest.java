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
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.List;
import java.util.Map;

/**
 * A single governed Agent-to-Agent (A2A) hop: source agent A invoking a skill on
 * target agent B. This is the A2A plane's request context — the analogue of
 * {@code McpRequest} on the MCP plane, but expressed purely in agent/skill/message
 * terms (never server/tool).
 *
 * <p>The A2A plane is a <b>fully independent</b> governance plane (decision
 * 2026-07-10): its engines ({@link A2aPolicyEngine}, {@link A2aLoopDetector},
 * {@link A2aApprovalGate}, {@link A2aSessionTracker}) are typed over this class and
 * do <b>not</b> reuse the MCP governance engines. It governs one hop (A→B) and
 * returns B's reply to A — no onward call, no agent loop.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class A2aRequest {

    /** Workspace that owns this hop (row-level isolation key). */
    private String workspaceId;

    /**
     * Identity of the caller. The controller first sets it to the raw bearer token from
     * {@code Authorization}, and authentication replaces it with the key's name before anything is
     * written. Until then it is a live credential, so it is left out of {@code toString()}: one logged
     * request would otherwise publish the key.
     */
    @ToString.Exclude
    private String principal;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String businessAuthorization;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String businessProof;

    private String businessRequestUri;
    private boolean businessSessionPresent;
    private java.util.UUID businessTaskId;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private java.util.function.BooleanSupplier businessStreamCurrent;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private com.dvarahq.gateway.core.auth.BusinessStreamActor businessStreamActor;

    /**
     * The id of the API key that authenticated this hop. {@link #principal} is the key's name, which a workspace
     * chooses, can reuse and can rename; the id is what attribution rests on. Authentication sets both, and both are
     * recorded on the hop row, the approval row and the A2A audit events.
     */
    private String apiKeyId;

    /**
     * The calling agent (source of the hop). Since the last agent of the verified delegation chain, else the
     * agent the API key is bound to, else null (a user or app caller). A self-declared header is never used.
     */
    private String sourceAgentId;

    /**
     * The active agent of the caller's workspace that the API key acts as, or null. Set whether or not a chain
     * came with the hop: it is what tells a hop with no chain from an agent apart from a user's.
     */
    private String boundAgentId;

    /**
     * The calling agent a service token names ({@code dvara_agent_caller}): the caller's agent for
     * allowed users' {@code agents} lists and the delegation chain, in place of an API key bound to one agent. Null
     * for an API key caller.
     */
    private String callingAgent;

    /** A service token caller's scopes, for the narrow {@code a2a:send:<agent>} check; null for a key. */
    private List<String> callerScopes;

    /**
     * The scopes of the key the auth step accepted: an API key's own (empty means unrestricted), or a service
     * token's stand-in key's. Read by a doorway whose rule is not one operation's scope, the agent-registry manifest.
     */
    private List<String> keyScopes;

    /**
     * The key's binding lets it start a chain of its own: a hop from it with no chain is a new root even where
     * the workspace requires agents to send their chain. False for an unbound key.
     */
    private boolean boundKeyMayStartChains;

    /** The peer agent being called (target of the hop). */
    private String targetAgentId;

    /** The skill/capability being invoked on the target agent. */
    private String skill;

    /**
     * How {@link #skill} was found. Null when nothing set it: a message hop with no skill then counts as
     * {@link A2aSkillResolution#ABSENT} (see {@link #skillUnresolved()}), so a path that forgets to set it fails closed.
     */
    private A2aSkillResolution skillResolution;

    /**
     * The controls that treated this hop's missing or conflicting skill restrictively, for example
     * {@code policy:p-1/rule-0} or {@code approval:refund*}. The audit filter writes {@code A2A_SKILL_UNRESOLVED} when
     * it is not empty.
     */
    @Builder.Default
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private List<String> skillUnresolvedControls = new java.util.ArrayList<>();

    /** JSON-RPC method, e.g. {@code message/send}. */
    private String operation;

    /**
     * Raw JSON-RPC params for the hop, forwarded verbatim to the peer by the connector. They can hold the delegation
     * token in {@code message.metadata["dvara.delegation"]}, the caller's or the one the gateway forwards, so
     * {@code toString()} shows them through {@link #paramsForLog()}, with the token redacted.
     */
    @ToString.Exclude
    private Map<String, Object> params;

    /** {@link #params} as {@code toString()} shows it: the delegation token replaced by {@code [redacted]}. */
    @ToString.Include(name = "params")
    private Object paramsForLog() {
        return A2aDelegationChain.redacted(params);
    }

    /**
     * The message decomposed into typed parts (populated from {@link #params} by the
     * A2A controller). Gives the governance engines — notably the PII scan — a
     * typed handle over each part's inline text without re-parsing the raw params.
     */
    private List<A2aMessagePart> messageParts;

    /** Distributed-trace id, propagated across the hop. */
    private String traceId;

    /** Session id correlating a chain of hops (drives loop detection). */
    private String sessionId;

    /**
     * The end user and tags the caller named: {@code X-Dvara-End-User} / {@code X-Dvara-Tags}, or the
     * {@code dvarahq.com/} keys of the protocol's {@code _meta} or {@code metadata}. Caller-asserted, never an
     * identity: recorded on the row and the audit events, offered to policy, and checked against budget caps scoped
     * to a tag. Never null; {@code CallerAttribution.NONE} when the caller named none.
     */
    @Builder.Default
    private com.dvarahq.gateway.core.attribution.CallerAttribution attribution =
            com.dvarahq.gateway.core.attribution.CallerAttribution.NONE;

    /** The tags this call is recorded and budgeted under: the caller's, its end user as {@code user}, its session. */
    public java.util.Map<String, String> recordedTags() {
        return (attribution != null ? attribution
                : com.dvarahq.gateway.core.attribution.CallerAttribution.NONE).recordedTags(sessionId);
    }

    /**
     * The A2A protocol version ({@code Major.Minor}) the caller's request is served in: what its
     * {@code A2A-Version} header or parameter named, or {@code 0.3} when it named none. Null on a request the gateway
     * built itself.
     */
    private String protocolVersion;

    /** Where {@link #protocolVersion} came from: {@code header}, {@code parameter} or {@code none}. */
    private String protocolVersionSource;

    /**
     * The JSON-RPC method name the caller sent ({@code SendMessage}, {@code message/send}, …), when it called
     * the plane's JSON-RPC endpoint. Null for a route doorway ({@code …/message:send}), where the route names the
     * operation. {@link #operation} is the version-neutral id either way.
     */
    private String callerMethod;

    /**
     * The extension URIs the caller asked to activate in its {@code A2A-Extensions} header, in its order, or
     * null when it sent none.
     */
    private List<String> requestedExtensions;

    /**
     * The extensions in use on this hop: asked for by the caller, allowed by the workspace and declared on the
     * peer's Agent Card. Sent to the peer in {@code A2A-Extensions}. Null until the extension check has run; empty
     * when none is in use.
     */
    private List<String> activeExtensions;

    /**
     * The extensions the peer said it activated, in the {@code A2A-Extensions} header of its answer, kept to
     * {@link #activeExtensions}. Null when the peer sent no such header.
     */
    private List<String> peerActivatedExtensions;

    /**
     * The user the verified {@code X-Dvara-Delegated-Authorization} token names ({@code sub}), its email and
     * groups, and the issuer that signed it. Null when there is no such token or it did not verify; never from a
     * header the gateway did not verify. For allowed users and A2A policy ({@code auth.sub}, {@code auth.groups}).
     */
    private String authSubject;
    private String authEmail;
    private java.util.List<String> authGroups;

    /**
     * The provenance labels of the untrusted content the hop's session took in ({@code PEER_AGENT},
     * {@code EXTERNAL_TOOL}), read before policy so an A2A rule can match {@code provenance}. Empty when the session
     * holds no mark; null when nothing read the marks (no session marks on this gateway). A label says content was
     * present, never that it caused the hop.
     */
    private java.util.List<String> provenanceLabels;
    private String authIssuer;

    /**
     * The caller signed in with a token from the customer's identity provider, sent as {@code Authorization}
     * (no API key). Its token is then also {@link #delegatedToken}, and an agent AgentRun manages receives that same
     * token unchanged instead of one swapped at the control plane. False for an API key or a service token.
     */
    private boolean callerSignedIn;

    /**
     * Caller-supplied delegated (on-behalf-of) bearer token from
     * {@code X-Dvara-Delegated-Authorization}. Transient — used to resolve the
     * credential for a DELEGATED peer; never persisted or logged. Excluded from
     * {@code toString()}/{@code equals()} so it can never leak via a logged request.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String delegatedToken;

    /**
     * Set when this call's token was exchanged (RFC 8693): what it is recorded as. Never a token. Null for a
     * call that sent a stored credential or the caller's own token.
     */
    private com.dvarahq.gateway.core.oauth.TokenExchangeAudit tokenExchange;

    /** {@code exchange} or {@code passthrough} for a DELEGATED call once its credential is chosen; else null. */
    private String delegationMode;

    /**
     * The caller's verifiable delegation chain: the whole {@code X-Dvara-Delegated-Authorization} value
     * when it starts with {@code DvaraDeleg }. Such a value is never a bearer token, so {@link #delegatedToken} is null
     * when this is set. Unverified until the verified-delegation filter reads it; forwarded to the peer only once it
     * verified. Never logged or compared.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String delegationChainHeader;

    /**
     * The authority the verified chain gives this hop, stamped once the chain verified and admitted the
     * hop. Null when the hop brought no chain. Later checks can only narrow it.
     */
    private A2aVerifiedDelegation verifiedDelegation;

    /**
     * The calling runtime's signed agent-call field ({@code X-Dvara-Agent-Call}), as sent. Null when the call
     * carried none. Checked once, on the first doorway check; passed on unchanged to the called agent once verified.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String agentCallHeader;

    /** The agent-call field once verified: who calls, for whom, in which run. Null when there is none. */
    private A2aAgentCall agentCall;

    /**
     * Resolved upstream credential for the target agent (set by the connector).
     * Excluded from {@code toString()}/{@code equals()} to avoid secret leakage in logs.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String resolvedCredential;

    /**
     * The client certificate this hop presents on the TLS handshake with the peer, read from
     * {@link #resolvedCredential} for a {@code STORED} {@code MUTUAL_TLS} agent. Null for every other hop. Holds the
     * private key, so it is excluded from {@code toString()}/{@code equals()}; records carry only its fingerprint.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.dvarahq.gateway.core.net.ClientCertificate clientCertificate;

    /**
     * Signs every request of this hop with AWS SigV4, for an {@code AWS_SIGV4} agent. Built from
     * {@link #resolvedCredential} before the hop is sent; null for every other hop. Holds the secret key, so it is
     * excluded from {@code toString()}/{@code equals()}.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.dvarahq.gateway.core.aws.UpstreamSigV4Signer upstreamSigner;

    /**
     * The caller's {@code X-Dvara-Delegation} token, or the one it carried in the message metadata. Unverified
     * until the delegation chain filter reads it; a signed credential of the chain, so never logged or compared.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String delegationToken;

    /**
     * The delegation chain this hop arrived with, verified. Null when the hop is the root of a new chain, or
     * when the guard is off.
     */
    private A2aDelegationChain delegation;

    /**
     * The chain forwarded to the peer, this hop appended and signed. Null when none is forwarded. Carried
     * by the connectors as {@code X-Dvara-Delegation}; never logged.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String outboundDelegation;

    /**
     * This hop's depth in its delegation chain, set when the delegation guard evaluates it; null when the
     * guard did not run. Recorded on the hop row with the chain's agents.
     */
    private Integer delegationDepth;

    /**
     * Set by the delegation guard in {@code observe} mode when it lets through a hop that {@code enforce}
     * would refuse: the reason, as {@code dvara_a2a_delegation_refused_total} labels it ({@code cycle},
     * {@code depth_exceeded}, {@code chain_required}). Null otherwise. Recorded on the hop row.
     */
    private String delegationWouldRefuse;

    /**
     * The grant a root key's new chain was admitted on, when the workspace requires one: {@code dvara_deleg}
     * (a verified {@code DvaraDeleg} chain) or {@code agent_call} (a verified agent-call field). Null when the rule did
     * not apply. Set by the delegation guard; recorded on the hop's audit events as {@code root_grant}.
     */
    private String rootGrant;

    /**
     * The delegation settings this hop was admitted under, read once when its chain is verified. The guard and
     * the forward use the same snapshot, so a settings change while the hop is in flight cannot make them disagree.
     * Null until the chain is checked.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private A2aDelegationSettings delegationSettings;

    /**
     * The key under which this hop took a place in its session's hop budget, or null when it took none. The
     * place is given back if the hop does not reach its peer.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String hopBudgetKey;

    /** The target agent resolved from the registry by the registry filter. */
    private A2aAgent resolvedAgent;

    /** Policy decision stamped by {@link A2aPolicyEngine} during the chain. */
    private String policyDecision;

    /** PII action stamped during request-side enforcement. */
    private String piiAction;

    /**
     * Set by the connector as it sends the hop to the peer. The hop row records it, and only a hop that reached
     * the peer is counted toward the quota and the invoice.
     */
    private boolean peerReached;

    /**
     * True when this hop invokes a skill but the gateway could not tell which one: none was named on a message
     * hop, or the hints conflicted. Skill-scoped controls then act as if their skill was named, never as if no skill
     * rule applies.
     */
    public boolean skillUnresolved() {
        if (skillResolution != null) {
            return skillResolution == A2aSkillResolution.ABSENT || skillResolution == A2aSkillResolution.AMBIGUOUS;
        }
        return skill == null && ("message/send".equals(operation) || "message/stream".equals(operation));
    }

    /** Records a control that acted on this hop's unresolved skill. */
    public void noteSkillUnresolved(String control) {
        if (skillUnresolvedControls == null) {
            skillUnresolvedControls = new java.util.ArrayList<>();
        }
        if (!skillUnresolvedControls.contains(control)) {
            skillUnresolvedControls.add(control);
        }
    }

    /**
     * The A2A protocol {@code contextId} carried on the inbound message
     * ({@code params.message.contextId}), or {@code null} if the client didn't set one.
     * The request-side fallback for hop-metering when the peer's Task result carries none.
     */
    public String messageContextId() {
        if (params == null) {
            return null;
        }
        Object message = params.get("message");
        if (message instanceof Map<?, ?> m) {
            Object contextId = m.get("contextId");
            return contextId != null && !contextId.toString().isBlank() ? contextId.toString() : null;
        }
        return null;
    }
}