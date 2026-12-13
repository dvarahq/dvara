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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Records a single MCP tool call for visibility and analytics.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class McpToolCallRecord {
    private String id;
    private String workspaceId;
    private String sessionId;
    private String traceId;
    private String serverId;
    private String toolName;
    private String operation;
    private String userId;
    private String policyDecision;
    private int httpStatus;
    private long latencyMs;
    private int responseBytes;
    private boolean isError;
    private String errorCode;
    private boolean piiInArgs;
    private boolean piiInResponse;
    private Instant timestamp;

    /**
     * {@code CredentialFingerprint.of} the stored credential this call resolved and sent upstream:
     * the same HMAC the LLM plane writes on {@code token_usage_records}, so one lookup answers "this server
     * credential leaked, what did it touch". Never the credential. Null when no stored credential was
     * used — see {@link #authMode} for why.
     */
    private String credentialFingerprint;

    /**
     * {@code STORED} or {@code DELEGATED} — the server's auth mode at call time, or null when the call never
     * resolved a server. A {@code DELEGATED} call forwarded the caller's own token and resolved no
     * stored credential, so its null fingerprint is a fact, not a gap.
     */
    private String authMode;

    /**
     * The tags the call was attributed to, as {@code cost_records.tags} holds them on the LLM plane: the
     * caller's tags, its end user as {@code user}, its session as {@code session}. Null when there are none.
     */
    private java.util.Map<String, String> tags;

    /**
     * how a {@code DELEGATED} call's token reached the upstream: {@code exchange} (RFC 8693) or
     * {@code passthrough} (the caller's own, by the operator's explicit choice). Null for a {@code STORED} call.
     */
    private String delegationMode;

    /** the fingerprint ({@code sha256:} and 12 hex digits) of the exchanged token sent. Null otherwise. */
    private String issuedTokenFingerprint;

    /** the {@code audience} the exchange asked for, or null. */
    private String exchangeAudience;

    /** the scopes of the exchanged token: those granted when the answer named them, else those asked for. */
    private java.util.List<String> exchangeScopes;

    /**
     * the containment of the server that ran the call, as the call's {@code MCP_TOOL_RESULT} record carries it
     * ({@code McpContainment.wire()}: {@code none}, {@code gateway-child}, {@code container}, {@code sandboxed},
     * {@code remote}), at the time of the call. Null when the call resolved no server, and on rows written before.
     */
    private String containment;
}