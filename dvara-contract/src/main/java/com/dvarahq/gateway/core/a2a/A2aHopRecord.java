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

/**
 * Per-hop metering row — the A2A analogue of {@code McpToolCallRecord} / a cost record.
 * One row per governed hop, workspace-scoped. Feeds usage/analytics and (later) chargeback.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class A2aHopRecord {
    private String id;
    private String workspaceId;
    private String sessionId;
    /**
     * The A2A protocol {@code contextId} — the server-generated id that groups related
     * tasks/messages into a conversation (#—). Unlike {@link #sessionId} (DVARA's optional
     * {@code X-Session-Id} correlation header), this is the protocol-native grouping and is
     * present on A2A responses. Nullable (older rows / hops where it couldn't be resolved).
     */
    private String contextId;
    private String traceId;
    private String sourceAgentId;
    private String targetAgentId;
    private String skill;
    private String operation;
    private String principal;
    /** The id of the API key that made the hop; {@link #principal} is its name. */
    private String apiKeyId;
    private String authMode;
    /**
     * The auth the hop used on the wire: the agent's scheme for a stored credential ({@code API_KEY},
     * {@code HTTP}, {@code OAUTH2}, {@code OPENID_CONNECT}, {@code MUTUAL_TLS}), {@code DELEGATED_BEARER} for the
     * caller's forwarded token, or {@code NONE}. Null when no agent resolved.
     */
    private String authScheme;
    /**
     * {@code CredentialFingerprint.of} the stored credential this hop sent to the peer: the same HMAC the
     * LLM plane writes on {@code token_usage_records} and the MCP plane on {@code mcp_tool_calls}, so one lookup
     * answers "this agent credential leaked, what did it touch". Never the credential. Null when no stored
     * credential was sent: a {@code DELEGATED} hop forwarded the caller's own token, and {@link #authScheme}
     * {@code NONE} sent nothing.
     */
    private String credentialFingerprint;
    private String policyDecision;
    private int httpStatus;
    private long latencyMs;
    private long responseBytes;
    private boolean error;
    private String errorCode;
    private boolean piiInRequest;
    private boolean piiInResponse;
    /**
     * The A2A {@code tenant} the caller put on its request, recorded and never trusted: it is not
     * forwarded and takes no part in any decision. Null when none.
     */
    private String requestedTenant;
    /** The A2A {@code tenant} DVARA sent to the peer (the registry's, or the card default). Null when none. */
    private String peerTenant;
    /**
     * The A2A version the gateway sent this peer ({@code 0.3}, {@code 1.0}), chosen from its Agent Card. Null
     * when no agent resolved, or when the peer offers no interface the gateway can use (the hop was refused).
     */
    private String peerA2aVersion;
    /** The binding the hop used ({@code JSONRPC}); null as for {@link #peerA2aVersion}. */
    private String peerA2aBinding;
    /**
     * True when the gateway refused the hop before it sent it to the peer (for a push notification: before it
     * tried delivery to the workspace's webhook). Such a hop is recorded and never counted or billed. False for a hop
     * that reached its peer, whatever the answer, and for rows from before the field. Primitive, as every boolean the
     * ingest batch carries is.
     */
    private boolean refusedBeforePeer;
    private Instant timestamp;

    /**
     * The tags the call was attributed to, as {@code cost_records.tags} holds them on the LLM plane: the
     * caller's tags, its end user as {@code user}, its session as {@code session}. Null when there are none.
     */
    private java.util.Map<String, String> tags;

    /**
     * How a {@code DELEGATED} call's token reached the upstream: {@code exchange} (RFC 8693) or
     * {@code passthrough} (the caller's own, by the operator's explicit choice). Null for a {@code STORED} call.
     */
    private String delegationMode;

    /** The fingerprint ({@code sha256:} and 12 hex digits) of the exchanged token sent. Null otherwise. */
    private String issuedTokenFingerprint;

    /** The {@code audience} the exchange asked for, or null. */
    private String exchangeAudience;

    /** The scopes of the exchanged token: those granted when the answer named them, else those asked for. */
    private java.util.List<String> exchangeScopes;
    /**
     * The hop's position in its delegation chain: the chain it arrived with plus this hop. Null when the
     * delegation guard did not run (mode off, no signing key, or a refusal before it).
     */
    private Integer delegationDepth;
    /** The agent ids of the chain the hop arrived with, oldest first; empty for a root; null as above. */
    private java.util.List<String> delegationChain;
    /**
     * Why the delegation guard would have refused this hop, when it let the hop through in {@code observe}
     * mode: {@code cycle}, {@code depth_exceeded} or {@code chain_required} (the {@code reason} label of
     * {@code dvara_a2a_delegation_refused_total}). Null for a clean hop, for a hop the guard refused, and whenever the
     * guard did not run. An invalid chain is refused in every mode, so it never appears here.
     */
    private String delegationWouldRefuse;
    /**
     * The verifiable delegation chain ({@code X-Dvara-Delegated-Authorization: DvaraDeleg …}) this hop
     * ran on, when it verified and its grants admitted the hop: the chain digest
     * ({@code BASE64URL(SHA-256(block[0] "\n" … "\n" block[n]))}, design {@code docs/18} § 6). The six
     * {@code verifiedDelegation*} fields are set together or not at all: null for a hop with no chain, and for a hop
     * whose chain was refused (its {@link #errorCode} is the refusal code). Never the header, a block or a signature.
     */
    private String verifiedDelegationDigest;
    /** The number of blocks in the verified chain; null as for {@link #verifiedDelegationDigest}. */
    private Integer verifiedDelegationDepth;
    /** The root block's {@code iss}: whose authority the chain started from. */
    private String verifiedDelegationRootIssuer;
    /** The leaf block's {@code sub}: the agent that acted on the authority. */
    private String verifiedDelegationSubject;
    /** The leaf block's {@code aud}: the target agents the chain may be presented to. */
    private java.util.List<String> verifiedDelegationAudience;
    /**
     * The leaf block's grants, the authority the hop ran on, each as {@code target · skill} (both globs, as
     * signed). The authority after every narrowing, so a page can say "narrowed to {@code payments-eu · refund}".
     */
    private java.util.List<String> verifiedDelegationGrants;

    /** {@code target · skill}, the form {@link #verifiedDelegationGrants} stores one grant in. */
    public static String grantSummary(A2aVerifiedDelegation.Grant grant) {
        return grant.target() + " · " + (grant.skill() != null ? grant.skill() : "*");
    }

    /** The builder Lombok completes, with the one hand-written setter the hop doorways share. */
    public static class A2aHopRecordBuilder {

        /**
         * The hop's verified delegation chain, from {@link A2aRequest#getVerifiedDelegation()}: every
         * {@code verifiedDelegation*} field from it, or every one null when {@code verified} is null (no chain, or a
         * refused one).
         */
        public A2aHopRecordBuilder verifiedDelegation(A2aVerifiedDelegation verified) {
            if (verified == null) {
                return verifiedDelegationDigest(null).verifiedDelegationDepth(null)
                        .verifiedDelegationRootIssuer(null).verifiedDelegationSubject(null)
                        .verifiedDelegationAudience(null).verifiedDelegationGrants(null);
            }
            return verifiedDelegationDigest(verified.chainDigest())
                    .verifiedDelegationDepth(verified.depth())
                    .verifiedDelegationRootIssuer(verified.rootIssuer())
                    .verifiedDelegationSubject(verified.leafSubject())
                    .verifiedDelegationAudience(verified.audience())
                    .verifiedDelegationGrants(verified.grants().stream().map(A2aHopRecord::grantSummary).toList());
        }
    }
}