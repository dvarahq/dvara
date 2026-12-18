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

import com.dvarahq.gateway.core.cost.BudgetCheckResult;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.Map;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class McpRequest {

    private String serverId;
    private String workspaceId;

    /** Raw client API key — secret; excluded from toString()/equals() so it never leaks via a logged request. */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String apiKey;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String businessAuthorization;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String businessProof;

    private boolean businessSessionPresent;
    private String businessRequestUri;
    private String businessVerifiedServer;
    private java.util.UUID businessTaskId;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private com.dvarahq.gateway.core.auth.BusinessStreamActor businessStreamActor;


    /**
     * The resolved key's opaque id, stamped by {@code McpAuthFilter} once the raw key above has been
     * looked up. Safe to log, audit and hand to a policy engine — which is the point: the policy
     * context takes an id on the LLM plane, this plane used to hand it the raw key, and a record that
     * prints every component was then one interpolated log line from publishing a live credential.
     */
    private String apiKeyId;

    private String userId;

    /**
     * How the caller authenticated — {@code api_key} or {@code oauth}. Stamped by
     * {@code McpAuthFilter}; recorded on the tool-call audit events and offered to policy.
     */
    private String authMethod;

    /**
     * For an OAuth caller, the authorization server that issued the access token, exactly as its
     * {@code iss} claim reads. Null for an API key. With {@link #userId} (the token's
     * {@code sub}) it names the caller unambiguously: a {@code sub} is unique only within its issuer.
     */
    private String authIssuer;

    /** The verified token's {@code sub}; null for an API key. For policy ({@code context.auth.sub}). */
    private String authSubject;

    /** The verified token's groups; null or empty for an API key. For policy ({@code context.auth.groups}). */
    private java.util.List<String> authGroups;

    /** C-AUTH A3 — the authenticated caller token/key scopes, retained for the tool-intent audit. */
    private java.util.List<String> authScopes;

    /**
     * C-AUTH — the user an API key or service caller acts for: the verified {@code X-Dvara-Delegated-Authorization}
     * token's {@code sub}, email and groups, read once by the auth filter for allowed users, policy-free listing and the
     * audit. Null when there is none.
     */
    private String delegatedUserId;
    private String delegatedUserEmail;
    private java.util.List<String> delegatedUserGroups;
    private String delegatedUserIssuer;
    /** C-AUTH A3 — the delegated user's token scopes, when the call carries one. */
    private java.util.List<String> delegatedUserScopes;

    /** C-AUTH A2 — the calling agent a service token names ({@code dvara_agent_caller}); null for none. */
    private String callingAgent;

    /** True only for an enrolled control-plane-issued runtime token doing catalogue-only startup discovery. */
    private boolean runtimeCatalogueDiscovery;

    /** C-AUTH — the caller's own name when {@link #userId} is the person it acts for: the key's or the service's. */
    private String callerPrincipal;

    /**
     * For an OAuth caller, the client the access token was issued to: a pre-registered id, a
     * dynamically registered one, or a Client ID Metadata Document URL. Null for an API key.
     */
    private String clientId;

    /**
     * How that client obtained its identifier, as far as its shape says: {@code metadata_document},
     * {@code registered} or {@code none}. Null for an API key.
     */
    private String clientRegistration;

    /** True when the client was accepted only through the DCR deprecation window. */
    private boolean clientDeprecated;

    private String operation;
    private String toolName;
    private Map<String, Object> body;
    private String traceId;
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
    private McpServer resolvedServer;

    /** Resolved upstream credential — secret; excluded from toString()/equals() to avoid leaking in logs. */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String resolvedCredential;

    /** caller-supplied delegated (on-behalf-of) bearer token from X-Dvara-Delegated-Authorization.
     *  Transient — used to set resolvedCredential for a DELEGATED server; never persisted or logged.
     *  Excluded from toString()/equals() so it can never surface via a logged request. */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String delegatedToken;

    /**
     * The delegation chain a run's runtime passes on ({@code X-Dvara-Delegation}), when it calls with the
     * agent's own token. The registry filter reads it, and the caller it records narrows the call. Signed by the
     * gateway; excluded from toString()/equals() like a token.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String delegationChainToken;

    /**
     * Set when this call's token was exchanged (RFC 8693): what it is recorded as. Never a token. Null for a
     * call that sent a stored credential or the caller's own token.
     */
    private com.dvarahq.gateway.core.oauth.TokenExchangeAudit tokenExchange;

    /** {@code exchange} or {@code passthrough} for a DELEGATED call once its credential is chosen; else null. */
    private String delegationMode;

    /**
     * The calling client's own request headers that could be passed on to the upstream server, by lower-case
     * name with the first value. Only names {@code McpUpstreamAuthRules.isForwardable} allows are captured, so never
     * {@code Authorization} or a cookie; a server forwards only the ones it lists. Not printed or compared.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private Map<String, String> clientHeaders;

    /**
     * For an OAuth caller, the access token's top-level claims with a text, number or true/false value, so an
     * upstream header can be templated from one ({@code {{claim.<name>}}}). Null for an API key. Not printed or
     * compared.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private Map<String, String> callerClaims;

    private String policyDecision;

    /**
     * Whether the {@code tools/call} arguments were checked against the tool's {@code inputSchema} and
     * conformed: {@code TRUE} when they did, {@code FALSE} when they did not and the violation was
     * only flagged, null when there was no schema to check them against. Offered to policy as
     * {@code mcp.args.schema_valid}, so an argument predicate can require arguments that were validated.
     */
    private Boolean argumentsSchemaValid;
    private String piiAction;
    private BudgetCheckResult budgetResult;

    /**
     * Told while the call is held for approval; null when the caller cannot be told, such as a REST call or a
     * native call without a {@code progressToken}. Not part of the request's identity or its printed form.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private McpApprovalHoldListener approvalHoldListener;

    /**
     * Told of the progress the upstream server sends for this call; null when the caller did not ask for
     * progress or cannot be told (a REST call, or a native call without a {@code progressToken}). The connector then
     * asks the server for none. Not part of the request's identity or its printed form.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private McpProgressListener progressListener;

    /**
     * How a progress message from the upstream server is screened before it reaches the caller: the message
     * to send, or {@code null} to send the numbers without it. Set by the injection filter, which screens it as it
     * screens a tool result. Null when nothing screens it.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private java.util.function.UnaryOperator<String> progressMessageScreen;

    /**
     * Whether the surface the call came in on can carry an MCP multi round-trip request back to the caller:
     * true on the REST surface, which passes a result and a retry through as JSON. False by default, so a surface
     * that cannot relay one (the native endpoint speaks a revision without them) never forwards a server's input
     * requests.
     */
    private boolean inputRequestsRelayable;

    /**
     * Whether the gateway itself answers a server's {@code sampling/createMessage} input request on this call, through
     * the LLM plane. Set by {@code McpInputRequestFilter} when the workspace chose it; the upstream connector
     * then declares the {@code sampling} capability to the server. False by default: sampling is refused.
     */
    private boolean samplingByGateway;

    /**
     * Whether the gateway also lets the model use the server's tools when it answers this call's sampling requests.
     * Set by {@code McpInputRequestFilter} when the workspace allows it; the upstream connector then declares
     * {@code sampling.tools} to the server. False by default: a sampling request with tools is refused.
     */
    private boolean samplingToolsByGateway;

    /** {@link #getSampledToolCheck()} for a tool a server offers a model in sampling, checked before the model call. */
    public static final String SAMPLED_TOOL_OFFER = "offer";
    /** {@link #getSampledToolCheck()} for a tool call a model asked for in sampling, checked before the server sees it. */
    public static final String SAMPLED_TOOL_CALL = "call";

    /**
     * Null for a call a client made. {@value #SAMPLED_TOOL_OFFER} or {@value #SAMPLED_TOOL_CALL} when this request is
     * the gateway checking a tool in a sampling exchange: it passes only the filters that check such tools
     * ({@link McpFilter#checksSampledToolOffers()}, {@link McpFilter#checksSampledToolCalls()}) and is never sent.
     */
    private String sampledToolCheck;

    /**
     * What the MCP client said about itself on this request: the protocol revision (the
     * {@code MCP-Protocol-Version} header, else {@code _meta}), and from a 2026-07-28 request's {@code _meta} its
     * name, version and declared capabilities. Caller-supplied, so it is evidence for the audit record, never
     * authorization. Null when not given.
     */
    private String mcpProtocolVersion;
    private String mcpClientName;
    private String mcpClientVersion;
    private java.util.List<String> mcpClientCapabilities;
    /**
     * Where {@link #mcpProtocolVersion} came from on {@code /mcp}: {@code header}, {@code meta}, or
     * {@code none} when the request named no revision and was served on the one the specification says to assume.
     * Null off {@code /mcp}.
     */
    private String mcpProtocolVersionSource;

    /**
     * The MCP revision the gateway spoke to the upstream server for this call: {@code 2026-07-28} when the
     * server speaks it, else the revision its {@code initialize} agreed. Set by the native connector; recorded on
     * {@code MCP_TOOL_RESULT}. Null when no MCP server was reached, or for a REST server.
     */
    private String upstreamProtocolVersion;

    /**
     * The MCP extensions granted to the caller on this request, by identifier with the caller's settings
     * object: what it declared in its {@code _meta} clientCapabilities that the workspace allows and the gateway can
     * relay. Empty when it declared none or none was granted.
     */
    private java.util.Map<String, Object> grantedExtensions;

    /**
     * The extensions the upstream server serving this call declares, as it declared them; null when that is
     * not known (a REST server, or no MCP server was reached). Set by the native connector.
     */
    private java.util.Map<String, Object> upstreamExtensions;

    /**
     * The extensions in use on this call: granted to the caller and declared by the upstream. The gateway
     * declared these to the upstream, and relays their data back; any other extension's data is removed.
     */
    private java.util.Set<String> negotiatedExtensions;

    /**
     * On {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel}, the task id the caller sent: the
     * gateway's sealed handle, given back in the result in place of the upstream's id. Null on any other request.
     */
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private String taskHandle;

    /**
     * Who may use the task the handle names: the caller that created it ({@code key:<api key id>}, or
     * {@code oauth:<issuer> <subject>}). Checked against this request's caller once it is authenticated.
     */
    private String taskOwner;

    /** A short, stable reference to the task for audit records; never the handle or the upstream id. */
    private String taskRef;

    /**
     * The approval a task runs under. On a {@code tools/call}, set by the approval gate when the call was
     * allowed after a hold, so a task the server answers with is bound to it. On a task method, what the task's handle
     * carries; {@code null} when the task was created without an approval.
     */
    private com.dvarahq.gateway.core.mcp.task.McpTaskApproval taskApproval;

    /** On a task method, the tool whose call created the task (from the handle), or {@code null}. */
    private String taskToolName;

    /**
     * Set once the task filter has checked a task method against the task's approval, so the approval gate does
     * not hold it again. A task method without it goes through the gate as any call does.
     */
    private boolean taskApprovalChecked;

    /**
     * What the response projection did to this call's result, as audit fields (field names and counts, never a
     * value); null when the workspace has it off. Recorded on {@code MCP_TOOL_RESULT}.
     */
    private java.util.Map<String, Object> responseProjection;

    /**
     * Set when the workspace's provenance rule asks for this call to be held for a human: the rule name the
     * approval gate records ({@code provenance:untrusted-content}). The session took in content from an untrusted
     * source, and this tool is consequential. Null when the rule does not apply.
     */
    private String provenanceHold;

    /**
     * Set when the gateway's own sampling answered a request this call's server made (a model answer the
     * gateway produced and handed to the server). The provenance rule marks the session with the server as the
     * source, unless the workspace trusts it.
     */
    private boolean samplingAnswered;

    /**
     * Set when the session's risk score is at or above the workspace's {@code session-risk.approve-at}: the
     * rule name the approval gate records ({@code session-risk:approve-at}). Null when it does not apply.
     */
    private String sessionRiskHold;

    /**
     * Set when a policy rule with {@code action: REQUIRE_APPROVAL} matched this call: the rule name the approval
     * gate records, {@code policy:<policy id>/<rule id>}. Null when no such rule matched. A rule that denies still
     * refuses the call first.
     */
    private String policyHold;

    /**
     * The request to ask an {@link ApprovalGate} whether a call to {@code toolName} on a server would wait
     * for a person, when no call is being made: the {@code tools/list} mark and a task's check. It carries the same
     * inputs a real {@code tools/call} carries once the registry has resolved its server: the workspace, the server's
     * id, the server itself with its synced catalog, and the tool. The destructive switch reads the tool's approved
     * hints from that catalog, so a probe without the server would treat every tool as missing and mark it.
     *
     * @param server the server as the workspace has it, with its synced catalog; {@code null} only when it cannot be
     *               found, and then the gate decides as for a tool that is not in any catalog
     */
    public static McpRequest toolCallProbe(String workspaceId, String serverId, McpServer server, String toolName,
                                           String sessionId) {
        return McpRequest.builder()
                .workspaceId(workspaceId)
                .serverId(serverId != null ? serverId : server != null ? server.getServerId() : null)
                .resolvedServer(server)
                .operation("tools/call")
                .toolName(toolName)
                .sessionId(sessionId)
                .build();
    }
}
