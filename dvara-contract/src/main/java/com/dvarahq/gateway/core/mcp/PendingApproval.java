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
import java.util.Set;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PendingApproval {
    private String eventId;
    private String workspaceId;
    private String serverId;
    private String toolName;
    private String sessionId;
    private String userId;
    /** the API key that made the call, or null (an OAuth caller). The control plane finds the call's environment by it. */
    private String apiKeyId;
    /**
     * the environment the call ran in, the API key's; null when the key is in none or there is no key.
     * The control plane fills it when the call is held. A decider's role in this environment decides whether they may decide.
     */
    private String environmentId;
    private Set<String> matchedRules;
    private Instant requestedAt;
    private Instant expiresAt;

    /**
     * what makes a retry "the same call" ({@link McpApprovalCallKey}). Written when the call is held, so a
     * retry after the approval was parked and decided can find the decision.
     */
    private String callKey;
    /** how long the approval stays parked if nobody decides in time; null when the timeout action is not park. */
    private Integer parkMaxAgeSeconds;
    /** when the wait ended with no decision and the approval was parked; null while it is still waiting. */
    private Instant parkedAt;
    /** when a parked approval is closed as expired. */
    private Instant parkExpiresAt;

    /**
     * what was held. Null (or {@link HeldCallKind#TOOL_CALL}) for an MCP tool call; {@link HeldCallKind#CHAT}
     * for a model call a policy rule held. A held chat call has no server, tool or session; it names the model, the
     * policy and the rule instead. Its prompt is not stored.
     */
    private String callKind;
    /** the model a held chat call asked for; null for a tool call. */
    private String model;
    /** the policy whose rule held the chat call; null for a tool call. */
    private String policyId;
    /** the rule that held the chat call; null for a tool call. */
    private String ruleId;
    /** the size of the held chat call's request in bytes (the prompt itself is not kept); null for a tool call. */
    private Integer requestBytes;

    /**
     * the held tool call's arguments as compact JSON text, for the approver to read. Sent only when the workspace sets
     * {@code approval.show-arguments}, and only after personal data and secrets in them were redacted; at most 4,096
     * bytes in UTF-8, cut on a whole character. Left out (null) otherwise, and whenever redaction could not run.
     * Kept on the approval row only, never in an audit record. Null for a chat call.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String argumentsPreview;
    /** true when {@link #argumentsPreview} was cut at the cap, so it may not be valid JSON; null when there is none. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean argumentsTruncated;

    /** whether this is a chat call a policy rule held, rather than an MCP tool call. Read from the kind. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isChatCall() {
        return HeldCallKind.CHAT.equals(callKind);
    }
}
